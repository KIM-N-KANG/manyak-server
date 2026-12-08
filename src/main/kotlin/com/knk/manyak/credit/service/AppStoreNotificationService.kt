package com.knk.manyak.credit.service

import com.knk.manyak.credit.alert.PaymentAlerts
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.credit.appstore.AppStoreSignatureVerifier
import com.knk.manyak.credit.appstore.AppStoreTransaction
import com.knk.manyak.credit.appstore.AppStoreVerificationException
import com.knk.manyak.credit.config.AppStorePaymentProperties
import com.knk.manyak.credit.config.CreditProduct
import com.knk.manyak.credit.config.GroblePaymentProperties
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.entity.CreditOrder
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
import java.time.Instant

/**
 * 4-1-20 App Store 서버 알림 수신(App Store Server Notifications V2). 처리와 무시는 모두 200이다.
 * 미설정 503과 검증 뒤 처리 중 서버 오류의 500, 인증서 폐기를 확인하지 못한 500은 전역 핸들러가 Sentry로 보낸다. 서명 검증 실패 401과 본문 400은 보내지 않는다(결정 27).
 */
@Service
class AppStoreNotificationService(
    private val properties: AppStorePaymentProperties,
    private val products: GroblePaymentProperties,
    private val verifier: AppStoreSignatureVerifier,
    private val orders: CreditOrderRepository,
    private val orderTransactions: AppStoreOrderTransactions,
    private val accounts: AccountQueryService,
    private val mapper: ObjectMapper,
    private val meters: MeterRegistry,
    environment: Environment,
) {
    private val allowSandbox = allowsAppStoreSandbox(environment)

    fun receive(body: ByteArray) {
        if (!appStoreNotificationsConfigured(properties, allowSandbox)) {
            // 놓친 환불을 나중에 조회할 방법이 없어 앱 구매와 달리 Sentry로 보낸다(결정 27).
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "App Store 결제가 설정되지 않았습니다.")
        }
        val signedPayload = try {
            mapper.readTree(body)
        } catch (_: JacksonException) {
            null
        }?.takeIf { it.isObject }?.path("signedPayload")?.takeIf { it.isString }?.stringValue()
            ?: invalid(HttpStatus.BAD_REQUEST)
        handle(signedPayload)
    }

    /**
     * 4-1-23 알림 이력 대사의 진입점. 이력의 서명된 알림을 서버 알림 수신과 같은 검증과 처리에 넘긴다.
     * 서명 검증 실패는 지표 `invalid`로 세고 401 예외를 던지며, 처리 중 예외는 그대로 던진다.
     */
    fun reprocess(signedPayload: String) = handle(signedPayload)

    private fun handle(signedPayload: String) {
        val result = try {
            val notification = verifier.verifyNotification(signedPayload)
            try {
                process(notification)
            } catch (_: DataIntegrityViolationException) {
                // 같은 거래의 주문을 앱 요청이나 다른 알림이 먼저 만들었다. 롤백된 뒤 그 주문을 기준으로 한 번 다시 처리한다.
                process(notification)
            }
        } catch (_: AppStoreVerificationException) {
            invalid(HttpStatus.UNAUTHORIZED)
        }
        meters.counter(METRIC, "result", result).increment()
    }

    private fun process(notification: JsonNode): String {
        val type = notification.path("notificationType").takeIf { it.isString }?.stringValue()
        if (type !in HANDLED_TYPES) return ignored(type, "종류")
        val data = notification.path("data")
        appStoreNotificationIgnoreReason(data, properties, allowSandbox)?.let { return ignored(type, it) }
        val signedTransaction = data.path("signedTransactionInfo").takeIf { it.isString }?.stringValue()
            ?: return ignored(type, "거래 없음")
        val transaction = AppStoreTransaction.from(verifier.verifyTransaction(signedTransaction)) ?: return ignored(type, "거래 ID")
        if (transaction.bundleId != properties.bundleId) return ignored(type, "번들")
        if (!appStoreEnvironmentAllowed(transaction.environment, allowSandbox)) return ignored(type, "환경")
        val order = orders.findByProviderRef(transaction.transactionId)
        if (order != null && order.provider != CreditOrderProvider.APP_STORE) return ignored(type, "다른 제공자의 주문")
        if (order != null && order.sandbox != transaction.sandbox) {
            // Sandbox와 운영 거래 ID가 겹친 주문이다. 다른 환경의 알림이 주문, 원장, 잔액을 바꾸지 않게 여기서 무시한다
            // (PAYMENT 5-5 "환경이 다른 주문의 서버 알림", 결정 31). 소비 정보 요청은 주문과 연결하지 않고 요청만 기록한다.
            // 거래 ID 원문은 남기지 않는다.
            if (type == CONSUMPTION_REQUEST) return recordConsumptionRequest(notification, null)
            logger.info("App Store 서버 알림 무시: 주문과 거래의 환경이 다릅니다. type={}, orderId={}, orderSandbox={}", type, order.publicId, order.sandbox)
            return "ignored"
        }
        val country = PaymentAlerts.appStoreCountry(transaction.storefront)
        return when (type) {
            CONSUMPTION_REQUEST -> recordConsumptionRequest(notification, order)
            ONE_TIME_CHARGE -> if (order != null) "duplicate" else create(type, transaction, checkRevocation = true) { userId, product ->
                orderTransactions.complete(userId, product, transaction.transactionId, sandbox = transaction.sandbox, country = country)
                "completed"
            }
            REFUND -> {
                val revokedAt = transaction.revocationDate ?: return ignored(type, "취소 시각 없음")
                if (order != null) {
                    outcome(type, orderTransactions.refund(order, revokedAt, country))
                } else {
                    create(type, transaction, checkRevocation = false) { userId, product ->
                        orderTransactions.markRefunded(userId, product, transaction.transactionId, revokedAt, sandbox = transaction.sandbox)
                        "marked"
                    }
                }
            }
            else -> { // REFUND_REVERSED
                val signedAt = Instant.ofEpochMilli(notification.path("signedDate").longValue())
                if (order != null) {
                    outcome(type, orderTransactions.reinstate(order, signedAt, country))
                } else {
                    // 결제가 유효한 거래다. 기준 시각을 남겨 그 전의 환불 알림이 뒤에 와도 회수하지 않는다.
                    create(type, transaction, checkRevocation = false) { userId, product ->
                        orderTransactions.complete(
                            userId, product, transaction.transactionId, eventAt = signedAt, sandbox = transaction.sandbox, country = country,
                        )
                        "completed"
                    }
                }
            }
        }
    }

    /**
     * 주문이 없는 거래를 거래의 계정 토큰이 가리키는 회원의 주문으로 만든다. 요청이 아니므로 정지 계정도 대상이다.
     * 판정에 맞지 않거나 회원이 없거나 탈퇴했으면 무시한다.
     */
    private fun create(
        type: String?, transaction: AppStoreTransaction, checkRevocation: Boolean, block: (Long, CreditProduct) -> String,
    ): String {
        appStoreRejection(transaction, properties.bundleId, products.products.mapTo(HashSet()) { it.id }, allowSandbox, checkRevocation)
            ?.let { return ignored(type, it.name) }
        val userId = appStoreAccount(transaction.appAccountToken)?.let(accounts::userIdOf)
            ?.let(accounts::statusOf)?.takeIf { it.status != UserStatus.DELETED }?.id
            ?: return ignored(type, "회원")
        return block(userId, products.products.single { it.id == transaction.productId })
    }

    private fun outcome(type: String?, result: String) = when (result) {
        AppStoreOrderTransactions.STALE -> ignored(type, "오래된 기준 시각")
        AppStoreOrderTransactions.MISMATCH -> ignored(type, "주문 상태")
        else -> result
    }

    /** 소비 정보 요청은 기록만 하고 주문과 잔액은 바꾸지 않는다. 거래 ID는 기록하지 않는다(5-4-3). */
    private fun recordConsumptionRequest(notification: JsonNode, order: CreditOrder?): String {
        logger.info(
            "App Store 소비 정보 요청: notificationId={}, orderId={}, environment={}",
            notification.path("notificationUUID").asString(), order?.publicId ?: "없음", notification.path("data").path("environment").asString(),
        )
        // Apple에 소비 정보를 보내는 응답(Send Consumption Information)은 인앱 구매 키를 발급한 뒤 여기에 붙인다(결정 27).
        return "consumption_request"
    }

    private fun ignored(type: String?, reason: String): String {
        logger.debug("App Store 서버 알림 무시: type={}, reason={}", type, reason)
        return "ignored"
    }

    private fun invalid(status: HttpStatus): Nothing {
        meters.counter(METRIC, "result", "invalid").increment()
        throw ResponseStatusException(status, "App Store 알림 검증 실패")
    }

    private companion object {
        val logger = LoggerFactory.getLogger(AppStoreNotificationService::class.java)
        const val METRIC = "manyak.payment.appstore.notification"
        const val ONE_TIME_CHARGE = "ONE_TIME_CHARGE"
        const val REFUND = "REFUND"
        const val CONSUMPTION_REQUEST = "CONSUMPTION_REQUEST"
        val HANDLED_TYPES = setOf(ONE_TIME_CHARGE, REFUND, "REFUND_REVERSED", CONSUMPTION_REQUEST)
    }
}

/** 번들 ID가 있고 운영 프로파일이면 앱 Apple ID도 있어야 서버 알림을 처리한다(5-3-3). */
internal fun appStoreNotificationsConfigured(properties: AppStorePaymentProperties, devProfile: Boolean): Boolean =
    properties.configured && (devProfile || properties.appAppleId.isNotBlank())

/** 알림 `data`의 번들, 환경, 앱 Apple ID 판정. 운영 환경 알림만 앱 Apple ID를 대조한다. 통과하면 null. */
internal fun appStoreNotificationIgnoreReason(data: JsonNode, properties: AppStorePaymentProperties, allowSandbox: Boolean): String? {
    val environment = data.path("environment").takeIf { it.isString }?.stringValue()
    val appAppleId = data.path("appAppleId")
    return when {
        data.path("bundleId").takeIf { it.isString }?.stringValue() != properties.bundleId -> "번들"
        !appStoreEnvironmentAllowed(environment, allowSandbox) -> "환경"
        environment.equals("Production", ignoreCase = true) &&
            !(appAppleId.isIntegralNumber && appAppleId.asString() == properties.appAppleId) -> "앱 Apple ID"
        else -> null
    }
}
