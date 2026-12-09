package com.knk.manyak.credit.service

import com.knk.manyak.credit.alert.PaymentAlerts
import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.credit.config.GooglePlayPaymentProperties
import com.knk.manyak.credit.config.GroblePaymentProperties
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.dto.CreditOrderStatus
import com.knk.manyak.credit.google.GooglePlayClient
import com.knk.manyak.credit.google.GooglePlayNotificationVerifier
import com.knk.manyak.credit.google.GooglePlayVerificationException
import com.knk.manyak.credit.repository.CreditOrderRepository
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.core.env.Environment
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.Base64

/**
 * 4-1-22 Google Play 실시간 알림 수신(Pub/Sub 푸시). 처리와 무시는 모두 200이다.
 * 구매 알림은 주문 없는 구매를 조회해 적립하고, 일회성 상품 전체 환불은 회수한다.
 * 회수는 무효 구매 대사와 같은 [GooglePlayOrderTransactions.reverse]이고, 재전송과 대사의 중복은 그 상태 재확인이 막는다.
 * 미설정 503과 검증 뒤 처리 중 서버 오류의 500은 전역 핸들러가 Sentry로 보낸다. 401과 400은 보내지 않는다(5-3-8).
 */
@Service
class GooglePlayNotificationService(
    private val properties: GooglePlayPaymentProperties,
    private val verifier: GooglePlayNotificationVerifier,
    private val orders: CreditOrderRepository,
    private val orderTransactions: GooglePlayOrderTransactions,
    private val products: GroblePaymentProperties,
    private val google: GooglePlayClient,
    private val purchases: GooglePlayPurchaseService,
    private val accounts: AccountQueryService,
    private val mapper: ObjectMapper,
    private val meters: MeterRegistry,
    environment: Environment,
) {
    private val devProfile = allowsGooglePlayTestPurchases(environment)

    fun receive(authorization: String?, body: ByteArray) {
        if (!properties.rtdnConfigured) {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Google Play 실시간 알림이 설정되지 않았습니다.")
        }
        // 검증 전에는 본문을 해석하지 않는다.
        val token = authorization?.substringAfter("Bearer ", "").orEmpty()
        if (token.isBlank() || !verifier.verify(token)) invalid(HttpStatus.UNAUTHORIZED)
        val message = try {
            mapper.readTree(body)
        } catch (_: JacksonException) {
            null
        }?.takeIf { it.isObject }?.path("message")?.takeIf { it.isObject } ?: invalid(HttpStatus.BAD_REQUEST)
        val data = message.text("data") ?: invalid(HttpStatus.BAD_REQUEST)
        meters.counter(METRIC, "result", process(data, message.text("messageId"))).increment()
    }

    private fun process(data: String, messageId: String?): String {
        val notification = try {
            mapper.readTree(Base64.getDecoder().decode(data))
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: JacksonException) {
            null
        }?.takeIf { it.isObject } ?: return ignored("풀 수 없는 알림", messageId)
        if (notification.text("packageName") != properties.packageName) return ignored("패키지", messageId)
        if (notification.has("testNotification")) {
            logger.info("Google Play 시험 알림: messageId={}", messageId)
            return "test"
        }
        notification.path("oneTimeProductNotification").takeIf { it.isObject }?.let { return purchased(it, messageId) }
        val voided = notification.path("voidedPurchaseNotification").takeIf { it.isObject } ?: return ignored("종류", messageId)
        if (voided.int("productType") != ONE_TIME_PRODUCT) return ignored("상품 종류", messageId)
        if (voided.int("refundType") != FULL_REFUND) return ignored("부분 환불", messageId)
        val token = voided.text("purchaseToken") ?: return ignored("풀 수 없는 알림", messageId)
        val order = orders.findByProviderRef(purchaseTokenHash(token))
            ?.takeIf { it.provider == CreditOrderProvider.GOOGLE_PLAY && it.status == CreditOrderStatus.COMPLETED }
        if (order == null || !orderTransactions.reverse(order.id)) {
            logger.debug("Google Play 실시간 알림 무시: reason=주문 불일치, messageId={}", messageId)
            return "skipped"
        }
        return "reversed"
    }

    /**
     * 앱이 구매 증빙을 보내지 못한 구매를 메운다(4-1-22 구매). 구매(1)만 처리하고 취소(2)는 무시한다.
     * 구매 적립과 같은 판정을 하되 요청 회원 대신 계정 식별값이 가리키는 회원에게 적립한다. 요청이 아니므로 정지 회원도 적립한다.
     * 구매 조회의 호출 실패는 그대로 던져 500으로 Pub/Sub의 재전송을 받는다.
     */
    private fun purchased(oneTime: JsonNode, messageId: String?): String {
        if (oneTime.int("notificationType") != PURCHASED) return ignored("종류", messageId)
        val token = oneTime.text("purchaseToken") ?: return ignored("풀 수 없는 알림", messageId)
        val product = products.products.find { it.id == oneTime.text("sku") } ?: return ignored("구매 판정 불일치", messageId)
        val reference = purchaseTokenHash(token)
        if (orders.findByProviderRef(reference) != null) return "duplicate"
        val purchase = try {
            google.getProductPurchase(properties.packageName, product.id, token)
        } catch (_: GooglePlayVerificationException) {
            return ignored("구매 판정 불일치", messageId)
        }
        val account = purchase.obfuscatedExternalAccountId ?: return ignored("회원을 정할 수 없는 구매", messageId)
        val allowTest = googlePlayTestPurchaseAllowed(devProfile, account, properties.testAccountIds)
        if (googlePlayRejection(purchase, product.id, account, allowTest) != null) return ignored("구매 판정 불일치", messageId)
        val userId = accounts.userIdOfGooglePlayAccount(account) ?: return ignored("회원을 정할 수 없는 구매", messageId)
        val order = try {
            orderTransactions.complete(
                userId, product, reference, token, country = PaymentAlerts.googlePlayCountry(purchase.regionCode), sandbox = purchase.purchaseType == 0,
            ).first
        } catch (exception: DataIntegrityViolationException) {
            // 같은 토큰의 앱 요청이 먼저 주문을 만들었으면 롤백됐고 적립은 그쪽이 했다. 그 주문이 없으면 다른 제약 위반이라
            // 다시 던져 500으로 Pub/Sub의 재전송을 받는다(GooglePlayPurchaseService.credit과 같다).
            if (orders.findByProviderRef(reference) == null) throw exception
            return "duplicate"
        }
        purchases.consume(order.id, order.productId, token)
        return "completed"
    }

    /** 구매 토큰은 기록하지 않는다(5-4-3). */
    private fun ignored(reason: String, messageId: String?): String {
        logger.debug("Google Play 실시간 알림 무시: reason={}, messageId={}", reason, messageId)
        return "ignored"
    }

    private fun invalid(status: HttpStatus): Nothing {
        meters.counter(METRIC, "result", "invalid").increment()
        throw ResponseStatusException(status, "Google Play 알림 검증 실패")
    }

    private fun JsonNode.text(name: String): String? = path(name).takeIf { it.isString }?.stringValue()

    private fun JsonNode.int(name: String): Int? = path(name).takeIf { it.isIntegralNumber }?.intValue()

    private companion object {
        val logger = LoggerFactory.getLogger(GooglePlayNotificationService::class.java)
        const val METRIC = "manyak.payment.googleplay.notification"
        const val ONE_TIME_PRODUCT = 2
        const val FULL_REFUND = 1
        const val PURCHASED = 1
    }
}
