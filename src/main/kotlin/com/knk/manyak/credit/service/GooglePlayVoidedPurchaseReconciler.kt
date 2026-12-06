package com.knk.manyak.credit.service

import com.knk.manyak.credit.config.GooglePlayPaymentProperties
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.dto.CreditOrderStatus
import com.knk.manyak.credit.entity.CreditOrder
import com.knk.manyak.credit.google.GooglePlayClient
import com.knk.manyak.credit.google.GooglePlayUnavailableException
import com.knk.manyak.credit.google.GooglePlayVerificationException
import com.knk.manyak.credit.repository.CreditOrderRepository
import com.knk.manyak.global.observability.StructuredLogger
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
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
        // 두 단계의 실패를 따로 격리한다. 목록 조회가 실패해도 소비 재시도는 실행한다(소비가 3일 밀리면 자동 환불).
        val reconciled = reverseVoided()
        val consumeRetried = retryConsumes()
        // 완료 로그는 목록 조회가 성공한 실행마다, 회수가 없어도 소비 재시도까지 끝난 뒤 남긴다(5-4 무효 구매 대사 완료).
        if (reconciled != null) {
            structuredLogger.event("google_play_voided_reconciled", "voided_scanned" to reconciled.first,
                "orders_reversed" to reconciled.second, "consume_retried" to consumeRetried)
        }
    }

    /** 목록 조회가 성공하면 (조회한 무효 구매 수, 회수한 주문 수), 실패하면 null. */
    private fun reverseVoided(): Pair<Int, Int>? {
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
            return voided.size to reversed
        } catch (exception: Exception) {
            // 원인 메시지에 토큰이나 조회 주소가 섞일 수 있어 클래스 이름만 남긴다.
            structuredLogger.event("google_play_voided_reconciliation_failed", "error" to exception.javaClass.simpleName)
            return null
        }
    }

    /** 회수가 먼저라 이번 실행에서 환불 상태가 된 주문은 토큰이 이미 지워져 소비하지 않는다. */
    /** 다시 처리한 소비 대기 주문 수. 소비 대기 조회가 실패하면 0. */
    private fun retryConsumes(): Int = try {
        orders.findGooglePlayConsumePending().onEach(::retryConsume).size
    } catch (exception: Exception) {
        logger.warn("Google Play 소비 재시도 실패: error={}", exception.javaClass.simpleName)
        0
    }

    private fun retryConsume(order: CreditOrder) {
        val token = order.consumeToken ?: return
        try {
            val purchase = try {
                google.getProductPurchase(properties.packageName, order.productId, token)
            } catch (_: GooglePlayVerificationException) {
                // Google Play가 모르는 토큰은 다시 조회해도 같으므로 소비 없이 토큰만 지운다.
                clear(order.id)
                return
            }
            when {
                // 소비 상태가 없는 응답은 판정할 수 없어 조회 실패로 보고 토큰을 남긴다.
                purchase.consumptionState == null -> purchases.consumeFailed(order.id, GooglePlayUnavailableException())
                purchase.purchaseState == 0 && purchase.consumptionState == 0 -> purchases.consume(order.id, order.productId, token)
                else -> clear(order.id)
            }
        } catch (exception: Exception) {
            purchases.consumeFailed(order.id, exception)
        }
    }

    private fun clear(orderId: Long) {
        orders.clearConsumeToken(orderId)
        purchases.countConsume("cleared")
    }

    private fun countVoided(result: String) = meters.counter("manyak.payment.googleplay.voided", "result", result).increment()

    private companion object {
        val logger = LoggerFactory.getLogger(GooglePlayVoidedPurchaseReconciler::class.java)
    }
}
