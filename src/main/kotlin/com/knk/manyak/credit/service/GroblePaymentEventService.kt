package com.knk.manyak.credit.service

import com.knk.manyak.credit.alert.PaymentAlerts
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.dto.CreditOrderStatus
import com.knk.manyak.credit.dto.CreditReason
import com.knk.manyak.credit.entity.GrobleRefundMark
import com.knk.manyak.credit.repository.GrobleRefundMarkRepository
import com.knk.manyak.credit.repository.CreditOrderRepository
import com.knk.manyak.credit.repository.CreditTransactionRepository
import com.knk.manyak.global.observability.analytics.ServerAnalytics
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.JsonNode
import java.time.Clock
import java.util.UUID

@Service
class GroblePaymentEventService(
    private val orders: CreditOrderRepository,
    private val transactions: CreditTransactionRepository,
    private val wallets: CreditWalletService,
    private val refundMarks: GrobleRefundMarkRepository,
    private val analytics: ServerAnalytics,
    private val alerts: PaymentAlerts,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** 모든 결제 경로에서 표식(merchantUid) → 주문 → 지갑 → 로트 순으로 잠근다. 주문 전이와 원장·잔액 갱신은 함께 커밋한다. */
    @Transactional
    fun process(event: JsonNode, deliveryKey: String?): String {
        val type = event.path("type").stringValue(null)
        logger.debug("그로블 웹훅 수신: type={}, deliveryKey={}", type, deliveryKey?.take(255))
        val obj = event.path("data").path("object")
        return when (type) {
            "payment.completed" -> complete(event, obj)
            "payment.refunded" -> refund(obj)
            else -> {
                logger.debug("그로블 웹훅 미지원 이벤트 무시: type={}", type)
                "ignored"
            }
        }
    }

    private fun complete(event: JsonNode, obj: JsonNode): String {
        val reference = obj.path("sellerReference").stringValue(null) ?: return ignored("sellerReference 없음")
        val publicId = try { UUID.fromString(reference) } catch (_: IllegalArgumentException) {
            return ignored("sellerReference UUID 오류")
        }
        val price = obj.path("pricing").path("finalAmount")
        if (!price.isIntegralNumber || !price.canConvertToLong()) {
            return ignored("주문 결제 금액 불일치")
        }
        val merchantUid = obj.path("merchantUid").stringValue(null)?.takeIf { it.isNotBlank() && it.length <= 255 }
            ?: return ignored("merchantUid 오류")
        val eventId = event.path("id").stringValue(null)?.takeIf { it.isNotBlank() && it.length <= 248 }
            ?: return ignored("이벤트 id 오류")
        val mark = lockMark(merchantUid)
        // 미매칭/금액 오류 완료는 기존 선도착 환불을 소비하지 않는다. 잠금용 NULL 행만 정리한다.
        var consumed = mark.refundAmount == null
        try {
            val order = orders.findByPublicIdForUpdate(publicId) ?: return ignored("주문 미매칭")
            if (order.provider != CreditOrderProvider.GROBLE) return "ignored"
            if (price.longValue() != order.priceKrw) return ignored("주문 결제 금액 불일치")
            consumed = true
            if (order.status != CreditOrderStatus.PENDING) return "ignored"
            if (mark.refundAmount == order.priceKrw) {
                val now = clock.instant()
                order.status = CreditOrderStatus.REFUNDED
                order.completedAt = now
                order.refundedAt = now
                order.providerRef = merchantUid
                analytics.paymentRefundSucceeded(order.id, order.userId, order.provider.name, order.productId, null)
                return "refunded"
            }
            if (mark.refundAmount != null) logger.warn("역순 환불 금액 불일치: orderId={}", order.id)
            val key = "groble:$eventId"
            wallets.reward(order.userId, order.creditAmount, CreditReason.PURCHASE, key, "CREDIT_ORDER", order.id)
            val transaction = transactions.findByIdempotencyKey(key) ?: error("구매 적립 원장이 없습니다: orderId=${order.id}")
            if (transaction.userId != order.userId || transaction.reason != CreditReason.PURCHASE ||
                transaction.amount != order.creditAmount || transaction.refType != "CREDIT_ORDER" || transaction.refId != order.id) {
                return ignored("다른 주문의 이벤트 id 중복")
            }
            order.status = CreditOrderStatus.COMPLETED
            order.completedAt = clock.instant()
            order.providerRef = merchantUid
            order.creditTransactionId = transaction.id
            analytics.paymentPurchaseSucceeded(order.id, order.userId, order.provider.name, order.productId, order.priceKrw, order.creditAmount)
            alerts.purchased(order, storeCountry = null)
            return "completed"
        } finally {
            if (consumed) refundMarks.delete(mark)
        }
    }

    private fun refund(obj: JsonNode): String {
        val merchantUid = obj.path("merchantUid").stringValue(null) ?: return ignored("환불 merchantUid 없음")
        val partial = obj.path("refund").path("partialRefund")
        if (!partial.isBoolean) return ignored("환불 partialRefund 오류")
        if (partial.booleanValue()) return ignored("부분 환불 미지원")
        if (merchantUid.isBlank() || merchantUid.length > 255) return ignored("환불 merchantUid 오류")
        val amount = obj.path("refund").path("amount")
        if (!amount.isIntegralNumber || !amount.canConvertToLong()) return ignored("환불 금액 오류")
        val mark = lockMark(merchantUid)
        val order = orders.findByProviderRefForUpdate(merchantUid)
        if (order == null) {
            if (mark.refundAmount == null) mark.refundAmount = amount.longValue()
            return "marked"
        }
        try {
            if (amount.longValue() != order.priceKrw) return ignored("환불 금액 불일치")
            if (order.provider != CreditOrderProvider.GROBLE || order.status != CreditOrderStatus.COMPLETED) return "ignored"
            val reversed = wallets.reverseLot(order.userId, checkNotNull(order.creditTransactionId), "CREDIT_ORDER", order.id)
            order.reversalShortfall = order.creditAmount - reversed
            order.status = CreditOrderStatus.REFUNDED
            order.refundedAt = clock.instant()
            analytics.paymentRefundSucceeded(order.id, order.userId, order.provider.name, order.productId, order.reversalShortfall)
            alerts.refunded(order, storeCountry = null)
            return "refunded"
        } finally {
            refundMarks.delete(mark)
        }
    }

    private fun lockMark(merchantUid: String): GrobleRefundMark {
        // 충돌 insert는 미커밋 행을 기다린다. insert와 SELECT 사이에 기존 행이 삭제됐으면 다시 만든다.
        while (true) {
            refundMarks.insertIfAbsent(merchantUid)
            refundMarks.findByIdForUpdate(merchantUid)?.let { return it }
        }
    }

    private fun ignored(reason: String): String {
        logger.warn("그로블 웹훅 무시: {}", reason)
        return "ignored"
    }

    private companion object {
        val logger = LoggerFactory.getLogger(GroblePaymentEventService::class.java)
    }
}
