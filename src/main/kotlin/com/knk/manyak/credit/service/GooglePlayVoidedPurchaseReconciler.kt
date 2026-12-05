package com.knk.manyak.credit.service

import com.knk.manyak.credit.config.GooglePlayPaymentProperties
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.dto.CreditOrderStatus
import com.knk.manyak.credit.entity.CreditOrder
import com.knk.manyak.credit.google.GooglePlayClient
import com.knk.manyak.credit.repository.CreditOrderRepository
import com.knk.manyak.global.observability.StructuredLogger
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Service
import java.time.Clock

/**
 * 4-1-21 Google Play 무효 구매 대사와 소비 재시도. 스케줄러가 고정 지연으로 부르며 예외를 밖으로 내보내지 않는다.
 * 매 실행이 조회 구간 전체와 토큰이 남은 주문 전체를 다시 읽으므로 실패한 주문은 다음 실행에서 다시 처리된다.
 */
@Service
class GooglePlayVoidedPurchaseReconciler(
    private val properties: GooglePlayPaymentProperties,
    private val google: GooglePlayClient,
    private val orders: CreditOrderRepository,
    private val orderTransactions: GooglePlayOrderTransactions,
    private val purchases: GooglePlayPurchaseService,
    private val structuredLogger: StructuredLogger,
    private val meters: MeterRegistry,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun run() {
        if (!properties.configured) return
        try {
            val voided = google.listVoidedPurchases(
                properties.packageName, clock.instant().minus(properties.voidedReconcile.lookback).toEpochMilli(),
            )
            var reversed = 0
            for (purchase in voided) {
                val order = orders.findByProviderRef(purchaseTokenHash(purchase.purchaseToken))
                    ?.takeIf { it.provider == CreditOrderProvider.GOOGLE_PLAY && it.status == CreditOrderStatus.COMPLETED }
                if (order == null) {
                    countVoided("skipped")
                    continue
                }
                try {
                    if (orderTransactions.reverse(order.id)) {
                        reversed++
                        countVoided("reversed")
                    } else {
                        countVoided("skipped")
                    }
                } catch (exception: Exception) {
                    structuredLogger.event("google_play_voided_order_failed", "order_id" to order.id, "error" to exception.javaClass.simpleName)
                }
            }
            if (reversed > 0) structuredLogger.event("google_play_voided_reconciled", "voided_scanned" to voided.size, "orders_reversed" to reversed)
            // 회수가 먼저라 환불 상태가 된 주문은 토큰이 이미 지워져 소비하지 않는다.
            orders.findGooglePlayConsumePending().forEach(::retryConsume)
        } catch (exception: Exception) {
            // 원인 메시지에 토큰이나 조회 주소가 섞일 수 있어 클래스 이름만 남긴다.
            structuredLogger.event("google_play_voided_reconciliation_failed", "error" to exception.javaClass.simpleName)
        }
    }

    private fun retryConsume(order: CreditOrder) {
        val token = order.consumeToken ?: return
        try {
            val purchase = google.getProductPurchase(properties.packageName, order.productId, token)
            if (purchase.purchaseState == 0 && purchase.consumptionState == 0) {
                purchases.consume(order.id, order.productId, token)
            } else {
                orders.clearConsumeToken(order.id)
                purchases.countConsume("cleared")
            }
        } catch (exception: Exception) {
            purchases.consumeFailed(order.id, exception)
        }
    }

    private fun countVoided(result: String) = meters.counter("manyak.payment.googleplay.voided", "result", result).increment()
}
