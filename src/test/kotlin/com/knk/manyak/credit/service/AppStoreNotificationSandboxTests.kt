package com.knk.manyak.credit.service

import com.knk.manyak.auth.dto.AccountStatusView
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.credit.appstore.AppStoreSignatureVerifier
import com.knk.manyak.credit.config.AppStorePaymentProperties
import com.knk.manyak.credit.config.CreditProduct
import com.knk.manyak.credit.config.GroblePaymentProperties
import com.knk.manyak.credit.repository.CreditOrderRepository
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/**
 * 3-2 `sandbox`, 5-4-9 구매 이벤트. 개발 프로파일의 Sandbox 구매 알림과 주문 없는 환불, 환불 번복이 만든 주문도 표식을 남긴다.
 * 통합 테스트 프로파일은 운영과 같은 비개발이라 Sandbox 알림을 무시하므로 서비스만 떼어 개발 프로파일로 본다.
 */
class AppStoreNotificationSandboxTests {
    private val mapper = JsonMapper.builder().build()
    private val products = GroblePaymentProperties(
        listOf(1000L, 2000L, 5000L, 10000L, 20000L, 50000L).map { CreditProduct("if_$it", it, 0, it, it) },
    )
    private val product = products.products.single { it.id == "if_5000" }
    private val member = UUID.randomUUID()
    private val verifier = mock(AppStoreSignatureVerifier::class.java)
    private val orderTransactions = mock(AppStoreOrderTransactions::class.java)
    private val accounts = mock(AccountQueryService::class.java).also {
        doReturn(7L).`when`(it).userIdOf(member)
        doReturn(AccountStatusView(7L, member, UserStatus.ACTIVE)).`when`(it).statusOf(7L)
    }
    private val service = AppStoreNotificationService(
        AppStorePaymentProperties(bundleId = BUNDLE, appAppleId = APP_APPLE_ID.toString()), products, verifier, mock(CreditOrderRepository::class.java), orderTransactions,
        accounts, mapper, SimpleMeterRegistry(), MockEnvironment().apply { setActiveProfiles("dev") },
    )

    @Test fun `개발 프로파일의 Sandbox 구매 알림은 Sandbox 표식으로 주문을 만들고 운영 거래는 표식이 없다`() {
        receive("ONE_TIME_CHARGE", "Sandbox", "tx-sandbox")
        receive("ONE_TIME_CHARGE", "Production", "tx-production")

        verify(orderTransactions).complete(7L, product, "tx-sandbox", null, true)
        verify(orderTransactions).complete(7L, product, "tx-production", null, false)
    }

    @Test fun `개발 프로파일의 주문 없는 Sandbox 환불 번복도 Sandbox 표식으로 주문을 만든다`() {
        val signedAt = receive("REFUND_REVERSED", "Sandbox", "tx-reversed")

        verify(orderTransactions).complete(7L, product, "tx-reversed", signedAt, true)
    }

    @Test fun `개발 프로파일의 주문 없는 Sandbox 환불은 Sandbox 표식으로 적립 없는 환불 주문을 만들고 운영 거래는 표식이 없다`() {
        val revokedAt = Instant.ofEpochMilli(Instant.now().toEpochMilli())

        receive("REFUND", "Sandbox", "tx-refund-sandbox", revokedAt)
        receive("REFUND", "Production", "tx-refund-production", revokedAt)

        verify(orderTransactions).markRefunded(7L, product, "tx-refund-sandbox", revokedAt, true)
        verify(orderTransactions).markRefunded(7L, product, "tx-refund-production", revokedAt, false)
    }

    /** [type] 알림과 그 안의 [environment] 거래를 검증기가 통과시킨 것으로 처리한다. 알림의 서명 시각을 돌려준다. */
    private fun receive(type: String, environment: String, transactionId: String, revokedAt: Instant? = null): Instant {
        val signedAt = Instant.ofEpochMilli(Instant.now().toEpochMilli())
        val transaction = mapOf(
            "transactionId" to transactionId, "bundleId" to BUNDLE, "productId" to product.id, "type" to "Consumable",
            "quantity" to 1, "appAccountToken" to member.toString(), "environment" to environment,
        ) + (revokedAt?.let { mapOf("revocationDate" to it.toEpochMilli()) } ?: emptyMap())
        val notification = mapOf(
            "notificationType" to type, "signedDate" to signedAt.toEpochMilli(),
            "data" to mapOf(
                "bundleId" to BUNDLE, "appAppleId" to APP_APPLE_ID, "environment" to environment,
                "signedTransactionInfo" to "tx:$transactionId",
            ),
        )
        doReturn(mapper.valueToTree<tools.jackson.databind.JsonNode>(notification)).`when`(verifier).verifyNotification("n:$transactionId")
        doReturn(mapper.valueToTree<tools.jackson.databind.JsonNode>(transaction)).`when`(verifier).verifyTransaction("tx:$transactionId")
        service.reprocess("n:$transactionId")
        return signedAt
    }

    private companion object {
        const val BUNDLE = "app.manyak.ios"
        const val APP_APPLE_ID = 1234567890L
    }
}
