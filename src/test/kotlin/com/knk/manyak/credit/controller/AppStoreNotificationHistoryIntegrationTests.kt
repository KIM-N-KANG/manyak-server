package com.knk.manyak.credit.controller

import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.credit.appstore.AppStoreApiException
import com.knk.manyak.credit.appstore.AppStoreServerApiClient
import com.knk.manyak.credit.appstore.AppStoreTestPki
import com.knk.manyak.credit.config.AppStorePaymentProperties
import com.knk.manyak.credit.config.GroblePaymentProperties
import com.knk.manyak.credit.dto.CreditOrderStatus
import com.knk.manyak.credit.dto.CreditReason
import com.knk.manyak.credit.repository.CreditOrderRepository
import com.knk.manyak.credit.repository.CreditTransactionRepository
import com.knk.manyak.credit.service.AppStoreNotificationHistoryReconciler
import com.knk.manyak.credit.service.AppStoreNotificationService
import com.knk.manyak.credit.service.AppStoreOrderTransactions
import com.knk.manyak.credit.service.CreditWalletService
import com.knk.manyak.global.observability.StructuredLogger
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.core.env.Environment
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** PAYMENT 5-5-10 App Store 알림 이력 행(4-1-23). App Store Server API 클라이언트는 공용 목이다. */
class AppStoreNotificationHistoryIntegrationTests : IntegrationTest() {
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var orders: CreditOrderRepository
    @Autowired private lateinit var transactions: CreditTransactionRepository
    @Autowired private lateinit var walletService: CreditWalletService
    @Autowired private lateinit var orderTransactions: AppStoreOrderTransactions
    @Autowired private lateinit var products: GroblePaymentProperties
    @Autowired private lateinit var properties: AppStorePaymentProperties
    @Autowired private lateinit var notifications: AppStoreNotificationService
    @Autowired private lateinit var structuredLogger: StructuredLogger
    @Autowired private lateinit var meters: MeterRegistry
    @Autowired private lateinit var api: AppStoreServerApiClient
    @Autowired private lateinit var reconciler: AppStoreNotificationHistoryReconciler
    @Autowired private lateinit var environment: Environment

    @BeforeEach fun clean() = cleaner.cleanAll()

    @Test fun `이력의 환불 알림과 구매 알림을 서버 알림과 같이 회수하고 적립하며 완료 로그를 한 번 남긴다`() {
        val refundedUser = user()
        val refundedTx = appStoreTransaction(refundedUser)
        complete(refundedUser, refundedTx)
        val buyer = user()
        val purchasedTx = appStoreTransaction(buyer)
        history(refund(refundedTx), sign(appStoreNotification("ONE_TIME_CHARGE", purchasedTx)))
        val refunded = metric("refunded")
        val completed = metric("completed")

        reconciler.run()

        assertThat(orders.findByProviderRef(refundedTx.id())!!.status).isEqualTo(CreditOrderStatus.REFUNDED)
        assertThat(walletService.balanceOf(refundedUser.id)).isZero()
        assertThat(orders.findByProviderRef(purchasedTx.id())!!.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(walletService.balanceOf(buyer.id)).isEqualTo(5000)
        assertThat(metric("refunded") - refunded).isEqualTo(1.0)
        assertThat(metric("completed") - completed).isEqualTo(1.0)
        verify(structuredLogger).event("app_store_notification_history_reconciled",
            mapOf("notifications_scanned" to 2, "notifications_failed" to 0))
    }

    @Test fun `대사는 현재 시각에서 29일 전부터 현재까지 조회한다`() {
        val now = Instant.parse("2026-12-07T03:00:00Z")
        `when`(api.notificationHistory(any() ?: now, any() ?: now)).thenReturn(emptyList())

        reconciler(Clock.fixed(now, ZoneOffset.UTC)).run()

        verify(api).notificationHistory(now.minus(Duration.ofDays(29)), now)
    }

    @Test fun `같은 이력을 다음 실행이 다시 읽어도 적립과 회수는 한 번이다`() {
        val refundedUser = user()
        val refundedTx = appStoreTransaction(refundedUser)
        complete(refundedUser, refundedTx)
        val buyer = user()
        val purchasedTx = appStoreTransaction(buyer)
        history(refund(refundedTx), sign(appStoreNotification("ONE_TIME_CHARGE", purchasedTx)))

        reconciler.run()
        reconciler.run()

        assertThat(orders.count()).isEqualTo(2)
        assertThat(ledger(CreditReason.PURCHASE)).hasSize(2)
        assertThat(ledger(CreditReason.PURCHASE_REVERSAL)).containsExactly(-5000L)
        assertThat(walletService.balanceOf(buyer.id)).isEqualTo(5000)
    }

    @Test fun `이력 조회가 실패하면 실패 로그만 남기고 완료 로그는 남기지 않는다`() {
        `when`(api.notificationHistory(any() ?: Instant.EPOCH, any() ?: Instant.EPOCH)).thenThrow(AppStoreApiException())

        reconciler.run()

        verify(structuredLogger).event("app_store_notification_history_failed", mapOf("error" to "AppStoreApiException"))
        assertThat(events("app_store_notification_history_reconciled")).isZero()
    }

    @Test fun `알림 하나의 처리 예외는 세고 나머지를 처리한 뒤 완료 로그에 남긴다`() {
        val refundedUser = user()
        val refundedTx = appStoreTransaction(refundedUser)
        complete(refundedUser, refundedTx)
        val buyer = user()
        val purchasedTx = appStoreTransaction(buyer)
        doThrow(IllegalStateException("저장 실패")).`when`(walletService).reverseLot(anyLong(), anyLong(), anyString(), anyLong())
        history(refund(refundedTx), sign(appStoreNotification("ONE_TIME_CHARGE", purchasedTx)))

        reconciler.run()

        assertThat(orders.findByProviderRef(refundedTx.id())!!.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(walletService.balanceOf(buyer.id)).isEqualTo(5000)
        verify(structuredLogger).event("app_store_notification_history_reconciled",
            mapOf("notifications_scanned" to 2, "notifications_failed" to 1))
    }

    @Test fun `받지 못한 알림이 없으면 완료 로그를 한 번 남기고 두 필드는 0이다`() {
        history()

        reconciler.run()

        verify(structuredLogger).event("app_store_notification_history_reconciled",
            mapOf("notifications_scanned" to 0, "notifications_failed" to 0))
    }

    @Test fun `인앱 구매 키 셋 중 하나가 비면 조회하지 않는다`() {
        val unconfigured = listOf(
            AppStorePaymentProperties.Api("", "issuer", "key"),
            AppStorePaymentProperties.Api("KEY", "", "key"),
            AppStorePaymentProperties.Api("KEY", "issuer", ""),
        )
        for (keys in unconfigured) {
            AppStoreNotificationHistoryReconciler(
                AppStorePaymentProperties(properties.bundleId, properties.appAppleId, keys), api, notifications, structuredLogger, environment,
            ).run()
        }

        verifyNoInteractions(api)
        assertThat(events("app_store_notification_history_reconciled")).isZero()
    }

    @Test fun `운영 프로파일에서 앱 Apple ID가 비면 조회하지 않는다`() {
        AppStoreNotificationHistoryReconciler(
            AppStorePaymentProperties(properties.bundleId, "", properties.api), api, notifications, structuredLogger, environment,
        ).run()

        verifyNoInteractions(api)
        assertThat(events("app_store_notification_history_reconciled")).isZero()
    }

    // --- 도우미 ---

    private fun user() = users.save(User(nickname = "구매 회원"))

    private fun reconciler(clock: Clock) = AppStoreNotificationHistoryReconciler(properties, api, notifications, structuredLogger, environment, clock)

    private fun complete(user: User, transaction: Map<String, Any?>) {
        orderTransactions.complete(user.id, products.products.single { it.id == "if_5000" }, transaction.id())
    }

    private fun refund(transaction: Map<String, Any?>) =
        sign(appStoreNotification("REFUND", transaction + ("revocationDate" to Instant.now().toEpochMilli())))

    private fun sign(payload: Map<String, Any?>) = AppStoreTestPki.sign(payload)

    private fun history(vararg signedPayloads: String) {
        `when`(api.notificationHistory(any() ?: Instant.EPOCH, any() ?: Instant.EPOCH)).thenReturn(signedPayloads.toList())
    }

    private fun Map<String, Any?>.id() = getValue("transactionId") as String

    private fun ledger(reason: CreditReason) = transactions.findAll().filter { it.reason == reason }.map { it.amount }

    private fun events(name: String) = mockingDetails(structuredLogger).invocations
        .count { it.method.name == "event" && it.arguments[0] == name }

    private fun metric(result: String) =
        meters.find("manyak.payment.appstore.notification").tag("result", result).counter()?.count() ?: 0.0
}
