package com.knk.manyak.credit.service

import com.knk.manyak.credit.alert.PaymentAlerts
import com.knk.manyak.global.observability.slack.OpsRequestContextResolver
import com.knk.manyak.auth.security.SuspensionGuard
import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.credit.config.GooglePlayPaymentProperties
import com.knk.manyak.credit.config.GroblePaymentProperties
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.dto.GooglePlayPurchaseResponse
import com.knk.manyak.credit.entity.CreditOrder
import com.knk.manyak.credit.google.GooglePlayClient
import com.knk.manyak.credit.google.GooglePlayProductPurchase
import com.knk.manyak.credit.google.GooglePlayUnavailableException
import com.knk.manyak.credit.google.GooglePlayVerificationException
import com.knk.manyak.credit.repository.CreditOrderRepository
import com.knk.manyak.global.error.CodedResponseStatusException
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.core.env.Environment
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** 4-1-18 Google Play 구매 적립. Google Play 호출은 트랜잭션 밖에서 하고 소비는 적립이 커밋된 뒤에 요청한다. */
@Service
class GooglePlayPurchaseService(
    private val properties: GooglePlayPaymentProperties,
    private val products: GroblePaymentProperties,
    private val google: GooglePlayClient,
    private val orders: CreditOrderRepository,
    private val orderTransactions: GooglePlayOrderTransactions,
    private val wallets: CreditWalletService,
    private val accounts: AccountQueryService,
    private val suspensionGuard: SuspensionGuard,
    private val meters: MeterRegistry,
    private val requestContexts: OpsRequestContextResolver,
    environment: Environment,
) {
    private val devProfile = allowsGooglePlayTestPurchases(environment)

    init {
        if (!devProfile && properties.testAccountsInvalid) {
            // 값은 남기지 않는다(5-1-4).
            logger.warn("Google Play 테스트 구매 허용 회원 목록에 표준 UUID가 아닌 값이 있어 운영 테스트 구매를 모두 거절합니다.")
        }
    }

    fun purchase(userId: Long, productId: String, token: String): GooglePlayPurchaseResponse {
        val (order, balance) = try {
            credit(userId, productId, token)
        } catch (exception: GooglePlayRejectedException) {
            count("rejected")
            logger.warn("앱 구매 거절: provider=GOOGLE_PLAY, reason={}", exception.reason)
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, REJECTED_MESSAGE)
        } catch (_: GooglePlayUnavailableException) {
            count("error")
            throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Google Play 연동에 실패했습니다.")
        } catch (exception: ResponseStatusException) {
            count(if (exception.statusCode.is4xxClientError) "rejected" else "error")
            throw exception
        } catch (exception: Exception) {
            count("error")
            throw exception
        }
        // 소비 대기 토큰은 완료 주문에만 남는다. 환불 상태가 되면 회수 트랜잭션이 지운다.
        order.consumeToken?.let { consume(order.id, order.productId, it) }
        return GooglePlayPurchaseResponse(order.publicId, balance)
    }

    /** 소비가 성공하면 토큰을 지운다. 실패는 경고만 남기고 토큰을 남겨 재요청과 대사가 다시 소비하게 한다. */
    fun consume(orderId: Long, productId: String, token: String) {
        try {
            google.consume(properties.packageName, productId, token)
            orders.clearConsumeToken(orderId)
            countConsume("consumed")
        } catch (exception: Exception) {
            consumeFailed(orderId, exception)
        }
    }

    fun consumeFailed(orderId: Long, exception: Exception) {
        // 원인 메시지에 토큰이 섞일 수 있어 클래스 이름만 남긴다.
        logger.warn("Google Play 소비 실패: orderId={}, error={}", orderId, exception.javaClass.simpleName)
        countConsume("failed")
    }

    fun countConsume(result: String) = meters.counter("manyak.payment.googleplay.consume", "result", result).increment()

    private fun credit(userId: Long, productId: String, token: String): Pair<CreditOrder, Long> {
        suspensionGuard.requireActive(userId)
        val product = products.products.find { it.id == productId }
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "지원하지 않는 이프 상품입니다.")
        if (!properties.configured) {
            // 예상한 미설정 응답이라 Sentry로 보내지 않는다(5-4-7은 500과 Google Play 조회 실패 502만 수집).
            throw CodedResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.SERVICE_UNAVAILABLE.name, "Google Play 결제가 설정되지 않았습니다.", reportable = false,
            )
        }
        val reference = purchaseTokenHash(token)
        existing(userId, productId, reference)?.let { return it }
        val purchase = try {
            google.getProductPurchase(properties.packageName, productId, token)
        } catch (_: GooglePlayVerificationException) {
            throw GooglePlayRejectedException(GooglePlayRejection.UNKNOWN_TOKEN)
        }
        val account = googlePlayAccountId(accounts.requirePublicIdOf(userId))
        val allowTest = googlePlayTestPurchaseAllowed(devProfile, account, properties.testAccountIds)
        googlePlayRejection(purchase, productId, account, allowTest)?.let { throw GooglePlayRejectedException(it) }
        return try {
            orderTransactions.complete(
                userId, product, reference, token,
                country = PaymentAlerts.googlePlayCountry(purchase.regionCode), request = requestContexts.current(),
                sandbox = purchase.purchaseType == 0,
            ).also { count("completed") }
        } catch (exception: DataIntegrityViolationException) {
            // 같은 토큰의 동시 요청에서 진 쪽이다. 롤백된 뒤 이긴 쪽 주문을 재요청처럼 응답한다.
            existing(userId, productId, reference) ?: throw exception
        }
    }

    /** 같은 토큰 해시의 주문. 본인의 같은 상품이면 적립 없이 응답하고 아니면 거절한다. 환불된 주문도 같다. */
    private fun existing(userId: Long, productId: String, reference: String): Pair<CreditOrder, Long>? {
        val order = orders.findByProviderRef(reference) ?: return null
        if (order.provider != CreditOrderProvider.GOOGLE_PLAY || order.userId != userId || order.productId != productId) {
            throw GooglePlayRejectedException(GooglePlayRejection.TOKEN_IN_USE)
        }
        count("duplicate")
        return order to wallets.balanceOf(userId)
    }

    private fun count(result: String) = meters.counter("manyak.payment.googleplay.purchase", "result", result).increment()

    private class GooglePlayRejectedException(val reason: GooglePlayRejection) : RuntimeException(reason.name)

    private companion object {
        val logger = LoggerFactory.getLogger(GooglePlayPurchaseService::class.java)
        const val REJECTED_MESSAGE = "Google Play 구매 검증에 실패했습니다."
    }
}

/** 앱 구매 거절 WARN의 사유 분류(5-4-3). 응답에는 싣지 않는다. */
enum class GooglePlayRejection {
    UNKNOWN_TOKEN, NOT_PURCHASED, PRODUCT_MISMATCH, QUANTITY, ACCOUNT_MISMATCH, PURCHASE_TYPE, TEST_PURCHASE, TOKEN_IN_USE,
}

/** 4-1-18 구매 판정. 통과하면 null. */
internal fun googlePlayRejection(
    purchase: GooglePlayProductPurchase,
    productId: String,
    accountId: String,
    allowTestPurchases: Boolean,
): GooglePlayRejection? = when {
    purchase.purchaseState != 0 -> GooglePlayRejection.NOT_PURCHASED
    purchase.productId != productId -> GooglePlayRejection.PRODUCT_MISMATCH
    purchase.quantity != null && purchase.quantity != 1 -> GooglePlayRejection.QUANTITY
    purchase.obfuscatedExternalAccountId != accountId -> GooglePlayRejection.ACCOUNT_MISMATCH
    purchase.purchaseType == null -> null
    purchase.purchaseType == 0 -> if (allowTestPurchases) null else GooglePlayRejection.TEST_PURCHASE
    else -> GooglePlayRejection.PURCHASE_TYPE // 프로모션(1), 리워드(2)와 앞으로 생길 유형
}

/**
 * 라이선스 테스트 구매(`purchaseType` 0) 허용(4-1-18, 4-1-22, 5-1-4). dev 프로파일이면 모두, 그 밖은 계정 식별값 [account]가
 * 허용 목록 회원의 것일 때만 연다. 구매 적립은 요청 회원의 값, 실시간 알림은 구매의 값을 넘긴다.
 */
internal fun googlePlayTestPurchaseAllowed(devProfile: Boolean, account: String?, testAccounts: Set<UUID>): Boolean =
    devProfile || testAccounts.any { googlePlayAccountId(it) == account }

/** dev 프로파일은 라이선스 테스트 구매를 모두 허용한다. 속성이나 환경 변수로 열 수 없다(5-1-4). 운영의 허용 회원 예외는 [googlePlayTestPurchaseAllowed]다. */
internal fun allowsGooglePlayTestPurchases(environment: Environment): Boolean = environment.matchesProfiles("dev")

/** 앱이 구매의 난독화 계정 ID에 넣는 값. 회원 공개 식별자(소문자 UUID 문자열)의 SHA-256 16진수 64자. */
internal fun googlePlayAccountId(publicId: UUID): String = purchaseTokenHash(publicId.toString())

/** 구매 토큰의 SHA-256 16진수 64자. 주문의 제공자 참조와 적립 멱등 키에 쓴다. */
internal fun purchaseTokenHash(token: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)))
