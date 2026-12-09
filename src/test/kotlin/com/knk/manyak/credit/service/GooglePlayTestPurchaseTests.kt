package com.knk.manyak.credit.service

import com.knk.manyak.auth.security.SuspensionGuard
import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.credit.config.CreditProduct
import com.knk.manyak.credit.config.GooglePlayPaymentProperties
import com.knk.manyak.credit.config.GroblePaymentProperties
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.dto.CreditOrderStatus
import com.knk.manyak.credit.entity.CreditOrder
import com.knk.manyak.credit.google.GooglePlayClient
import com.knk.manyak.credit.google.GooglePlayProductPurchase
import com.knk.manyak.credit.repository.CreditOrderRepository
import com.knk.manyak.global.observability.slack.OpsRequestContext
import com.knk.manyak.global.observability.slack.OpsRequestContextResolver
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.ArgumentMatchers.isNull
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

/**
 * 4-1-18 테스트 구매 허용과 5-5-10 "테스트 구매 허용 목록 미설정", "구매 유형"의 개발 프로파일 행.
 * 통합 테스트는 목록 하나가 켜진 비개발 프로파일이라 목록 값과 프로파일을 바꿔야 하는 행은 서비스만 떼어 본다.
 */
class GooglePlayTestPurchaseTests {
    private val tester = UUID.fromString("5d3b8e21-4f7a-4c19-8e6d-a2b4c6d8e0f1")
    private val products = GroblePaymentProperties(
        listOf(1000L, 2000L, 5000L, 10000L, 20000L, 50000L).map { CreditProduct("if_$it", it, 0, it, it) },
    )
    private val google = mock(GooglePlayClient::class.java).also {
        doReturn(GooglePlayProductPurchase(0, 0, "if_5000", 1, 0, googlePlayAccountId(tester)))
            .`when`(it).getProductPurchase(PACKAGE, "if_5000", TOKEN)
    }
    private val orderTransactions = mock(GooglePlayOrderTransactions::class.java)
    private val accounts = mock(AccountQueryService::class.java).also { doReturn(tester).`when`(it).requirePublicIdOf(7L) }
    private val requestContexts = mock(OpsRequestContextResolver::class.java).also { doReturn(OpsRequestContext.NONE).`when`(it).current() }

    private fun service(testAccounts: String, profile: String) = GooglePlayPurchaseService(
        GooglePlayPaymentProperties(serviceAccountJson = "test-only", packageName = PACKAGE, testAccounts = testAccounts),
        products, google, mock(CreditOrderRepository::class.java), orderTransactions, mock(CreditWalletService::class.java), accounts,
        mock(SuspensionGuard::class.java), SimpleMeterRegistry(), requestContexts, MockEnvironment().apply { setActiveProfiles(profile) },
    )

    @Test fun `운영 프로파일에서 목록이 비었거나 표준 UUID가 아닌 값이 섞이면 허용 회원의 테스트 구매도 400이고 주문을 만들지 않는다`() {
        for (testAccounts in listOf("", "$tester,not-a-uuid", "$tester".uppercase())) {
            assertThatThrownBy { service(testAccounts, "prod").purchase(7L, "if_5000", TOKEN) }
                .`as`(testAccounts)
                .isInstanceOfSatisfying(ResponseStatusException::class.java) { assertThat(it.statusCode).isEqualTo(HttpStatus.BAD_REQUEST) }
        }
        verifyNoInteractions(orderTransactions)
    }

    @Test fun `개발 프로파일의 테스트 구매는 목록과 무관하게 표식을 남겨 적립하고 소비한다`() {
        val order = CreditOrder(
            userId = 7L, productId = "if_5000", provider = CreditOrderProvider.GOOGLE_PLAY, status = CreditOrderStatus.COMPLETED,
            priceKrw = 5000, creditAmount = 5000, providerRef = purchaseTokenHash(TOKEN), consumeToken = TOKEN, sandbox = true,
        )
        val product = products.products.single { it.id == "if_5000" }
        doReturn(order to 5000L).`when`(orderTransactions).complete(
            anyLong(), any(CreditProduct::class.java) ?: product, anyString(), anyString(), isNull(),
            any(OpsRequestContext::class.java) ?: OpsRequestContext.NONE, eq(true),
        )

        val response = service("", "dev").purchase(7L, "if_5000", TOKEN)

        assertThat(response.balance).isEqualTo(5000)
        verify(orderTransactions).complete(7L, product, purchaseTokenHash(TOKEN), TOKEN, null, OpsRequestContext.NONE, true)
        verify(google).consume(PACKAGE, "if_5000", TOKEN)
    }

    private companion object {
        const val PACKAGE = "app.manyak.test"
        const val TOKEN = "token-dev-license-test"
    }
}
