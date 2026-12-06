package com.knk.manyak.credit.service

import com.knk.manyak.credit.config.GooglePlayPaymentProperties
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.dto.CreditOrderStatus
import com.knk.manyak.credit.google.GooglePlayNotificationVerifier
import com.knk.manyak.credit.repository.CreditOrderRepository
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.Base64

/**
 * 4-1-22 Google Play 실시간 알림 수신(Pub/Sub 푸시). 처리와 무시는 모두 200이다.
 * 회수는 무효 구매 대사와 같은 [GooglePlayOrderTransactions.reverse]이고, 재전송과 대사의 중복은 그 상태 재확인이 막는다.
 * 미설정 503과 검증 뒤 처리 중 서버 오류의 500은 전역 핸들러가 Sentry로 보낸다. 401과 400은 보내지 않는다(5-3-8).
 */
@Service
class GooglePlayNotificationService(
    private val properties: GooglePlayPaymentProperties,
    private val verifier: GooglePlayNotificationVerifier,
    private val orders: CreditOrderRepository,
    private val orderTransactions: GooglePlayOrderTransactions,
    private val mapper: ObjectMapper,
    private val meters: MeterRegistry,
) {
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
    }
}
