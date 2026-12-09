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

/** Google Play 주문의 트랜잭션 경계. 주문 생성과 적립, 회수는 각각 한 트랜잭션이다. */
@Service
class GooglePlayOrderTransactions(
    private val orders: CreditOrderRepository,
    private val transactions: CreditTransactionRepository,
    private val wallets: CreditWalletService,
    private val analytics: ServerAnalytics,
    private val alerts: PaymentAlerts,
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * 같은 토큰의 동시 요청은 제공자 참조 유니크 위반으로 한쪽만 주문을 만든다. 적립이 실패하면 주문도 남지 않는다.
     * [country]는 구매 조회의 `regionCode`이고 Slack 알림에만 쓴다(5-4-7). [request]는 구매 적립 요청의 값으로 주문에 저장한다.
     * [sandbox]는 라이선스 테스트 구매다. 주문에 표식을 남기고 구매 이벤트를 발행하지 않으며 Slack 알림은 테스트로 표시한다(4-1-18, 5-4-9).
     */
    @Transactional
    fun complete(
        userId: Long, product: CreditProduct, reference: String, token: String, country: String? = null, request: OpsRequestContext = OpsRequestContext.NONE,
        sandbox: Boolean = false,
    ): Pair<CreditOrder, Long> {
        val now = clock.instant()
        val order = orders.saveAndFlush(CreditOrder(
            userId = userId, productId = product.id, provider = CreditOrderProvider.GOOGLE_PLAY,
            status = CreditOrderStatus.COMPLETED, priceKrw = product.appPriceKrw, creditAmount = product.totalCredits,
            providerRef = reference, createdAt = now, completedAt = now, consumeToken = token, sandbox = sandbox,
            requestPlatform = request.platform, requestCountry = request.country, requestLanguage = request.language,
            requestAppVersion = request.appVersion,
        ))
        val key = "google-play:$reference"
        val reward = wallets.reward(userId, order.creditAmount, CreditReason.PURCHASE, key, "CREDIT_ORDER", order.id)
        check(reward.rewarded) { "Google Play 구매 적립 원장이 이미 있습니다: orderId=${order.id}" }
        order.creditTransactionId = checkNotNull(transactions.findByIdempotencyKey(key)).id
        if (!sandbox) {
            analytics.paymentPurchaseSucceeded(order.id, userId, order.provider.name, order.productId, order.priceKrw, order.creditAmount)
        }
        alerts.purchased(order, country)
        return order to reward.balance
    }

    /** 주문을 잠근 뒤 완료 상태일 때만 회수한다. 무효 구매의 재조회와 다중 인스턴스 실행은 상태 재확인이 막는다. */
    @Transactional
    fun reverse(orderId: Long): Boolean {
        val order = orders.findByIdForUpdate(orderId) ?: return false
        if (order.provider != CreditOrderProvider.GOOGLE_PLAY || order.status != CreditOrderStatus.COMPLETED) return false
        val reversed = wallets.reverseLot(order.userId, checkNotNull(order.creditTransactionId), "CREDIT_ORDER", order.id)
        order.reversalShortfall = order.creditAmount - reversed
        order.status = CreditOrderStatus.REFUNDED
        order.refundedAt = clock.instant()
        order.consumeToken = null
        analytics.paymentRefundSucceeded(
            order.id, order.userId, order.provider.name, order.productId, order.reversalShortfall,
            insertIdPrefix = "voided:${order.publicId}",
        )
        // 무효 구매 목록과 실시간 알림에는 구매 국가가 없다.
        alerts.refunded(order, null)
        return true
    }
}
