package com.knk.manyak.credit.service

import com.knk.manyak.global.observability.slack.OpsRequestContext
import com.knk.manyak.credit.alert.PaymentAlerts
import com.knk.manyak.credit.config.CreditProduct
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.dto.CreditOrderStatus
import com.knk.manyak.credit.dto.CreditReason
import com.knk.manyak.credit.entity.CreditOrder
import com.knk.manyak.credit.repository.CreditOrderRepository
import com.knk.manyak.credit.repository.CreditTransactionRepository
import com.knk.manyak.global.observability.analytics.ServerAnalytics
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant

/**
 * App Store 주문의 트랜잭션 경계(4-1-19, 4-1-20). 생성, 회수, 재적립은 각각 한 트랜잭션이다.
 * 주문 생성의 동시 경쟁은 제공자 참조(거래 ID) 유니크 위반으로 한쪽만 남는다. 잠금 순서는 주문, 지갑, 로트다.
 */
@Service
class AppStoreOrderTransactions(
    private val orders: CreditOrderRepository,
    private val transactions: CreditTransactionRepository,
    private val wallets: CreditWalletService,
    private val analytics: ServerAnalytics,
    private val alerts: PaymentAlerts,
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * 완료 주문과 구매 적립. 주문보다 먼저 온 환불 번복은 [eventAt]에 번복의 서명 시각을 남겨 그 전의 환불 알림을 무시하게 한다.
     * [sandbox] 거래의 주문은 표식을 남기고 구매 이벤트를 발행하지 않는다(4-1-19, 5-4-9). Slack 알림은 테스트로 표시해 보낸다.
     * [country]는 거래 `storefront`의 두 글자 코드이고 Slack 알림에만 쓴다(5-4-7). [request]는 구매 적립 요청의 값으로 주문에 저장한다.
     */
    @Transactional
    fun complete(
        userId: Long, product: CreditProduct, transactionId: String, eventAt: Instant? = null, sandbox: Boolean = false,
        country: String? = null, request: OpsRequestContext = OpsRequestContext.NONE,
    ): Pair<CreditOrder, Long> {
        val now = clock.instant()
        val order = orders.saveAndFlush(CreditOrder(
            userId = userId, productId = product.id, provider = CreditOrderProvider.APP_STORE,
            status = CreditOrderStatus.COMPLETED, priceKrw = product.appPriceKrw, creditAmount = product.totalCredits,
            providerRef = transactionId, createdAt = now, completedAt = now, providerEventAt = eventAt, sandbox = sandbox,
            requestPlatform = request.platform, requestCountry = request.country, requestLanguage = request.language,
            requestAppVersion = request.appVersion,
        ))
        val key = "app-store:$transactionId"
        val reward = wallets.reward(userId, order.creditAmount, CreditReason.PURCHASE, key, "CREDIT_ORDER", order.id)
        check(reward.rewarded) { "App Store 구매 적립 원장이 이미 있습니다: orderId=${order.id}" }
        order.creditTransactionId = checkNotNull(transactions.findByIdempotencyKey(key)).id
        if (!sandbox) {
            analytics.paymentPurchaseSucceeded(order.id, userId, order.provider.name, order.productId, order.priceKrw, order.creditAmount)
        }
        alerts.purchased(order, country)
        return order to reward.balance
    }

    /**
     * 주문보다 먼저 온 환불. 적립 없는 환불 상태로 만들어 뒤늦은 구매 증빙과 구매 알림이 적립하지 못하게 한다.
     * [sandbox] 거래면 주문에 표식을 남긴다(3-2 `sandbox`).
     */
    @Transactional
    fun markRefunded(userId: Long, product: CreditProduct, transactionId: String, revokedAt: Instant, sandbox: Boolean = false) {
        val now = clock.instant()
        val order = orders.saveAndFlush(CreditOrder(
            userId = userId, productId = product.id, provider = CreditOrderProvider.APP_STORE,
            status = CreditOrderStatus.REFUNDED, priceKrw = product.appPriceKrw, creditAmount = product.totalCredits,
            providerRef = transactionId, createdAt = now, completedAt = now, refundedAt = now, reversalShortfall = 0,
            providerEventAt = revokedAt, sandbox = sandbox,
        ))
        analytics.paymentRefundSucceeded(order.id, userId, order.provider.name, order.productId, 0)
    }

    /** 환불 알림. 기준 시각이 주문의 기준 시각보다 클 때만 기록하고 완료 주문이면 구매 로트의 남은 수량을 회수한다. */
    @Transactional
    fun refund(order: CreditOrder, revokedAt: Instant, country: String? = null): String {
        val locked = lockNewer(order, revokedAt) ?: return STALE
        if (locked.status != CreditOrderStatus.COMPLETED) return MISMATCH
        val reversed = wallets.reverseLot(locked.userId, checkNotNull(locked.creditTransactionId), "CREDIT_ORDER", locked.id)
        locked.reversalShortfall = locked.creditAmount - reversed
        locked.status = CreditOrderStatus.REFUNDED
        locked.refundedAt = clock.instant()
        analytics.paymentRefundSucceeded(locked.id, locked.userId, locked.provider.name, locked.productId, locked.reversalShortfall)
        alerts.refunded(locked, country)
        return "refunded"
    }

    /**
     * 환불 번복 알림. 환불 주문이면 회수했던 수량(총량에서 부족분을 뺀 값)을 다시 적립하고 완료 상태로 되돌린다.
     * 재적립 키에 번복의 서명 시각을 넣어 다시 환불된 뒤의 새 번복도 적립한다(5-2-2). 분석 이벤트는 발행하지 않고 Slack 알림만 보낸다.
     */
    @Transactional
    fun reinstate(order: CreditOrder, signedAt: Instant, country: String? = null): String {
        val locked = lockNewer(order, signedAt) ?: return STALE
        if (locked.status != CreditOrderStatus.REFUNDED) return MISMATCH
        val reclaimed = locked.creditAmount - checkNotNull(locked.reversalShortfall)
        if (reclaimed > 0) {
            val key = "app-store:refund-reversed:${locked.providerRef}:${signedAt.toEpochMilli()}"
            wallets.reward(locked.userId, reclaimed, CreditReason.PURCHASE, key, "CREDIT_ORDER", locked.id)
            locked.creditTransactionId = checkNotNull(transactions.findByIdempotencyKey(key)).id
        }
        locked.status = CreditOrderStatus.COMPLETED
        locked.refundedAt = null
        locked.reversalShortfall = null
        alerts.reinstated(locked, reclaimed, country)
        return "reinstated"
    }

    /** 주문을 잠그고 [eventAt]이 기록된 기준 시각보다 크면 기록한다. 이하이면 null이다. 상태가 맞지 않아도 기록은 남긴다(4-1-20). */
    private fun lockNewer(order: CreditOrder, eventAt: Instant): CreditOrder? {
        val locked = checkNotNull(orders.findByIdForUpdate(order.id))
        if (locked.providerEventAt?.let { eventAt <= it } == true) return null
        locked.providerEventAt = eventAt
        return locked
    }

    companion object {
        /** 기준 시각이 주문에 기록한 값 이하인 알림. */
        const val STALE = "stale"
        /** 알림 종류와 주문 상태가 맞지 않음. 기준 시각은 기록했다. */
        const val MISMATCH = "mismatch"
    }
}
