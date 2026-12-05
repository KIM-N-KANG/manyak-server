package com.knk.manyak.credit.google

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withException
import org.springframework.test.web.client.response.MockRestResponseCreators.withServerError
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient
import java.io.IOException
import java.net.SocketTimeoutException

/** Google Play Developer API 응답 해석과 오류 구분. 가짜 서버로 검증하고 실제 Google은 호출하지 않는다. */
class RestGooglePlayClientTests {
    private val builder = RestClient.builder().baseUrl("https://androidpublisher.googleapis.com")
    private val server = MockRestServiceServer.bindTo(builder).build()
    private val client = RestGooglePlayClient(builder.build()) { "test-only-access-token" }
    private val base = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications/app.test/purchases"
    private val productUrl = "$base/products/if_5000/tokens/test-token"
    private val voidedUrl = "$base/voidedpurchases?startTime=1000&type=0"

    @Test fun `구매 상태와 판정 필드를 읽고 Bearer로 인증한다`() {
        server.expect(requestTo(productUrl)).andExpect(method(HttpMethod.GET))
            .andExpect(header("Authorization", "Bearer test-only-access-token"))
            .andRespond(withSuccess("""{"purchaseState":0,"consumptionState":1,"productId":"if_5000","quantity":1,"purchaseType":0,"obfuscatedExternalAccountId":"abc"}""", MediaType.APPLICATION_JSON))
        val purchase = client.getProductPurchase("app.test", "if_5000", "test-token")
        assertThat(purchase.purchaseState).isZero()
        assertThat(purchase.consumptionState).isEqualTo(1)
        assertThat(purchase.productId).isEqualTo("if_5000")
        assertThat(purchase.quantity).isEqualTo(1)
        assertThat(purchase.purchaseType).isZero()
        assertThat(purchase.obfuscatedExternalAccountId).isEqualTo("abc")
        server.verify()
    }

    @Test fun `생략된 선택 필드는 null이고 생략된 productId는 요청 경로의 상품이다`() {
        server.expect(requestTo(productUrl)).andRespond(withSuccess("""{"purchaseState":0}""", MediaType.APPLICATION_JSON))
        val purchase = client.getProductPurchase("app.test", "if_5000", "test-token")
        assertThat(purchase.productId).isEqualTo("if_5000")
        assertThat(purchase.quantity).isNull()
        assertThat(purchase.purchaseType).isNull()
        assertThat(purchase.consumptionState).isNull()
        assertThat(purchase.obfuscatedExternalAccountId).isNull()
    }

    @Test fun `구매 상태가 없거나 숫자가 아닌 응답은 해석할 수 없는 응답으로 연동 실패다`() {
        for (body in listOf("{}", """{"purchaseState":"0"}""", """{"purchaseState":0,"quantity":"x"}""", "not-json")) {
            server.reset()
            server.expect(requestTo(productUrl)).andRespond(withSuccess(body, MediaType.APPLICATION_JSON))
            assertThatThrownBy { client.getProductPurchase("app.test", "if_5000", "test-token") }
                .isInstanceOf(GooglePlayUnavailableException::class.java).hasNoCause()
        }
    }

    @Test fun `400과 404는 Google Play가 모르는 토큰으로 검증 실패이며 원문을 담지 않는다`() {
        for (status in listOf(HttpStatus.BAD_REQUEST, HttpStatus.NOT_FOUND)) {
            server.reset()
            server.expect(requestTo(productUrl)).andRespond(withStatus(status).body("private-test-token"))
            assertThatThrownBy { client.getProductPurchase("app.test", "if_5000", "test-token") }
                .isInstanceOf(GooglePlayVerificationException::class.java)
                .hasMessageNotContaining("test-token").hasNoCause()
        }
    }

    @Test fun `시간 초과, 5xx, 인증 실패는 주소와 토큰 없이 연동 실패로 바꾼다`() {
        server.expect(requestTo(productUrl)).andRespond(withServerError().body("private-test-token"))
        assertFailsQuietly { client.getProductPurchase("app.test", "if_5000", "test-token") }
        server.reset()
        server.expect(requestTo(productUrl)).andRespond(withStatus(HttpStatus.UNAUTHORIZED))
        assertFailsQuietly { client.getProductPurchase("app.test", "if_5000", "test-token") }
        server.reset()
        server.expect(requestTo(productUrl)).andRespond(withException(SocketTimeoutException("Read timed out $productUrl")))
        assertFailsQuietly { client.getProductPurchase("app.test", "if_5000", "test-token") }
        server.reset()
        server.expect(requestTo(productUrl)).andRespond(withException(IOException("private-test-token")))
        assertFailsQuietly { client.getProductPurchase("app.test", "if_5000", "test-token") }
        val failingAuth = RestGooglePlayClient(builder.build()) { throw IllegalArgumentException("private-test-key") }
        assertFailsQuietly { failingAuth.getProductPurchase("app.test", "if_5000", "test-token") }
    }

    @Test fun `소비는 consume 경로에 POST하고 실패는 연동 실패다`() {
        server.expect(requestTo("$productUrl:consume")).andExpect(method(HttpMethod.POST))
            .andExpect(header("Authorization", "Bearer test-only-access-token")).andRespond(withSuccess())
        client.consume("app.test", "if_5000", "test-token")
        server.verify()
        server.reset()
        server.expect(requestTo("$productUrl:consume")).andRespond(withServerError())
        assertFailsQuietly { client.consume("app.test", "if_5000", "test-token") }
    }

    @Test fun `무효 구매 목록은 일회성 상품 종류로 다음 페이지 토큰이 없을 때까지 모두 읽는다`() {
        server.expect(requestTo(voidedUrl)).andRespond(withSuccess(
            """{"tokenPagination":{"nextPageToken":"next+/="},"voidedPurchases":[{"purchaseToken":"first","voidedTimeMillis":"2000"}]}""",
            MediaType.APPLICATION_JSON))
        server.expect(requestTo("$voidedUrl&token=next%2B%2F%3D")).andRespond(withSuccess(
            """{"voidedPurchases":[{"purchaseToken":"second"}]}""", MediaType.APPLICATION_JSON))
        val purchases = client.listVoidedPurchases("app.test", 1000)
        assertThat(purchases.map { it.purchaseToken }).containsExactly("first", "second")
        assertThat(purchases.first().voidedTimeMillis).isEqualTo(2000)
        server.verify()
    }

    @Test fun `빈 목록은 정상이고 같은 페이지 토큰의 반복과 토큰 없는 항목은 연동 실패다`() {
        server.expect(requestTo(voidedUrl)).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON))
        assertThat(client.listVoidedPurchases("app.test", 1000)).isEmpty()
        server.reset()
        server.expect(requestTo(voidedUrl)).andRespond(withSuccess("""{"tokenPagination":{"nextPageToken":"same"}}""", MediaType.APPLICATION_JSON))
        server.expect(requestTo("$voidedUrl&token=same")).andRespond(withSuccess("""{"tokenPagination":{"nextPageToken":"same"}}""", MediaType.APPLICATION_JSON))
        assertFailsQuietly { client.listVoidedPurchases("app.test", 1000) }
        server.reset()
        server.expect(requestTo(voidedUrl)).andRespond(withSuccess("""{"voidedPurchases":[{"orderId":"x"}]}""", MediaType.APPLICATION_JSON))
        assertFailsQuietly { client.listVoidedPurchases("app.test", 1000) }
    }

    private fun assertFailsQuietly(call: () -> Unit) {
        assertThatThrownBy { call() }.isInstanceOf(GooglePlayUnavailableException::class.java).hasNoCause()
            .hasMessageNotContaining("test-token").hasMessageNotContaining("androidpublisher")
    }
}
