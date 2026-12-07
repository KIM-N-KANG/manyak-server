package com.knk.manyak.credit.service

import com.knk.manyak.credit.alert.PaymentAlerts
import com.knk.manyak.global.observability.slack.OpsRequestContextResolver
import com.knk.manyak.auth.security.SuspensionGuard
import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.credit.appstore.AppStoreSignatureVerifier
import com.knk.manyak.credit.appstore.AppStoreTransaction
import com.knk.manyak.credit.appstore.AppStoreRevocationUncheckedException
import com.knk.manyak.credit.appstore.AppStoreVerificationException
import com.knk.manyak.credit.config.AppStorePaymentProperties
import com.knk.manyak.credit.config.GroblePaymentProperties
import com.knk.manyak.credit.dto.AppStorePurchaseResponse
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.entity.CreditOrder
import com.knk.manyak.credit.repository.CreditOrderRepository
import com.knk.manyak.global.error.CodedResponseStatusException
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.core.env.Environment
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

/** 4-1-19 App Store 구매 적립. 서명된 거래를 검증만 하고 App Store를 호출하지 않는다. */
@Service
class AppStorePurchaseService(
    private val properties: AppStorePaymentProperties,
    private val products: GroblePaymentProperties,
    private val verifier: AppStoreSignatureVerifier,
    private val orders: CreditOrderRepository,
    private val orderTransactions: AppStoreOrderTransactions,
    private val wallets: CreditWalletService,
    private val accounts: AccountQueryService,
    private val suspensionGuard: SuspensionGuard,
    private val meters: MeterRegistry,
    private val requestContexts: OpsRequestContextResolver,
    environment: Environment,
) {
    private val devSandbox = allowsAppStoreSandbox(environment)

    init {
        if (!devSandbox && properties.sandboxAccountsInvalid) {
            // 값은 남기지 않는다(5-1-4).
            logger.warn("Sandbox 허용 회원 목록에 표준 UUID가 아닌 값이 있어 운영 Sandbox 거래를 모두 거절합니다.")
        }
    }

    fun purchase(userId: Long, signedTransaction: String): AppStorePurchaseResponse {
        val (order, balance) = try {
            credit(userId, signedTransaction)
        } catch (exception: AppStoreRejectedException) {
            count("rejected")
            logger.warn("앱 구매 거절: provider=APP_STORE, reason={}", exception.reason)
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "App Store 구매 검증에 실패했습니다.")
        } catch (exception: ResponseStatusException) {
            count(if (exception.statusCode.is4xxClientError) "rejected" else "error")
            throw exception
        } catch (exception: Exception) {
            count("error")
            throw exception
        }
        return AppStorePurchaseResponse(order.publicId, balance)
    }

    private fun credit(userId: Long, signedTransaction: String): Pair<CreditOrder, Long> {
        suspensionGuard.requireActive(userId)
        if (!properties.configured) {
            // 예상한 미설정 응답이라 Sentry로 보내지 않는다. 서버 알림의 미설정 503과 다르다(5-3-8).
            throw CodedResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.SERVICE_UNAVAILABLE.name, "App Store 결제가 설정되지 않았습니다.", reportable = false,
            )
        }
        val transaction = try {
            AppStoreTransaction.from(verifier.verifyTransaction(signedTransaction))
        } catch (_: AppStoreVerificationException) {
            null
        } catch (_: AppStoreRevocationUncheckedException) {
            // 폐기 여부를 확인하지 못했다. 주문을 만들지 않고 앱이 같은 거래로 다시 보내게 한다(4-2-12, 5-3-3).
            // Google Play 조회 실패 502와 같이 Sentry로 보낸다(5-3-8, 5-4).
            throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "App Store 인증서 폐기 여부를 확인하지 못했습니다.")
        } ?: throw AppStoreRejectedException(AppStoreRejection.SIGNATURE)
        val account = appStoreAccount(transaction.appAccountToken)
        val requester = accounts.requirePublicIdOf(userId)
        val allowSandbox = appStoreSandboxAllowed(devSandbox, account, requester, properties.sandboxAccountIds)
        appStoreRejection(transaction, properties.bundleId, productIds(), allowSandbox, checkRevocation = true)
            ?.let { throw AppStoreRejectedException(it) }
        if (account != requester) {
            throw AppStoreRejectedException(AppStoreRejection.ACCOUNT)
        }
        existing(userId, transaction)?.let { return it }
        val product = products.products.single { it.id == transaction.productId }
        return try {
            orderTransactions.complete(
                userId, product, transaction.transactionId, sandbox = transaction.sandbox,
                country = PaymentAlerts.appStoreCountry(transaction.storefront), request = requestContexts.current(),
            ).also { count("completed") }
        } catch (exception: DataIntegrityViolationException) {
            // 같은 거래의 동시 요청이나 구매 알림에서 진 쪽이다. 롤백된 뒤 이긴 쪽 주문을 재요청처럼 응답한다.
            existing(userId, transaction) ?: throw exception
        }
    }

    /**
     * 같은 거래 ID의 주문. 본인 것이면 구매 알림이 만든 주문과 적립 없는 환불 주문도 적립 없이 응답한다.
     * Sandbox와 운영 거래 ID가 겹친 것이면 같은 회원이어도 이미 쓰인 거래로 거절한다(결정 31).
     */
    private fun existing(userId: Long, transaction: AppStoreTransaction): Pair<CreditOrder, Long>? {
        val order = orders.findByProviderRef(transaction.transactionId) ?: return null
        if (order.provider != CreditOrderProvider.APP_STORE || order.userId != userId || order.sandbox != transaction.sandbox) {
            throw AppStoreRejectedException(AppStoreRejection.TRANSACTION_IN_USE)
        }
        count("duplicate")
        return order to wallets.balanceOf(userId)
    }

    private fun productIds() = products.products.mapTo(HashSet()) { it.id }

    private fun count(result: String) = meters.counter("manyak.payment.appstore.purchase", "result", result).increment()

    private class AppStoreRejectedException(val reason: AppStoreRejection) : RuntimeException(reason.name)

    private companion object {
        val logger = LoggerFactory.getLogger(AppStorePurchaseService::class.java)
    }
}

/** 앱 구매 거절 WARN과 서버 알림 무시 DEBUG의 사유 분류(5-4-3). 응답에는 싣지 않는다. */
enum class AppStoreRejection {
    SIGNATURE, BUNDLE, ENVIRONMENT, PRODUCT_TYPE, PRODUCT, QUANTITY, REVOKED, ACCOUNT, TRANSACTION_IN_USE,
}

/** 4-1-19 거래 판정 중 회원과 무관한 조건. 통과하면 null. 주문 없는 환불과 환불 번복은 취소 시각을 보지 않는다(4-1-20). */
internal fun appStoreRejection(
    transaction: AppStoreTransaction,
    bundleId: String,
    productIds: Set<String>,
    allowSandbox: Boolean,
    checkRevocation: Boolean,
): AppStoreRejection? = when {
    transaction.bundleId != bundleId -> AppStoreRejection.BUNDLE
    !appStoreEnvironmentAllowed(transaction.environment, allowSandbox) -> AppStoreRejection.ENVIRONMENT
    transaction.type != "Consumable" -> AppStoreRejection.PRODUCT_TYPE
    transaction.productId !in productIds -> AppStoreRejection.PRODUCT
    transaction.quantity != 1 -> AppStoreRejection.QUANTITY
    checkRevocation && transaction.revocationDate != null -> AppStoreRejection.REVOKED
    else -> null
}

/**
 * 운영(`Production`)은 늘 허용하고 Sandbox는 [allowSandbox]일 때만 허용한다. 대소문자를 구분하지 않는다(4-2-12, 4-2-13).
 * [allowSandbox]는 구매 적립이면 [appStoreSandboxAllowed](개발 환경 전부, 운영은 허용 회원 본인), 서버 알림이면 개발 환경만이다.
 */
internal fun appStoreEnvironmentAllowed(environment: String?, allowSandbox: Boolean): Boolean =
    environment.equals("Production", ignoreCase = true) || (allowSandbox && environment.equals("Sandbox", ignoreCase = true))

/** dev 프로파일은 Sandbox 거래와 알림을 모두 처리한다. 속성이나 환경 변수로 열 수 없다(5-1-4). 운영 구매의 허용 회원 예외는 [appStoreSandboxAllowed]다. */
internal fun allowsAppStoreSandbox(environment: Environment): Boolean = environment.matchesProfiles("dev")

/**
 * 구매 적립의 Sandbox 허용(4-1-19, 5-1-4). dev 프로파일이면 모두, 그 밖은 서명된 거래의 계정 토큰이 요청 회원이고
 * 그 회원이 허용 목록에 있을 때만 연다. 서버 알림은 이 판정을 쓰지 않는다(운영은 Sandbox 알림을 계속 무시).
 */
internal fun appStoreSandboxAllowed(devProfile: Boolean, account: UUID?, requester: UUID, sandboxAccounts: Set<UUID>): Boolean =
    devProfile || (account == requester && requester in sandboxAccounts)

/** 앱이 거래의 `appAccountToken`에 넣는 회원 공개 식별자. 표준 UUID 문자열이 아니면 null. */
internal fun appStoreAccount(token: String?): UUID? =
    token?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.takeIf { it.toString() == token.lowercase() }
