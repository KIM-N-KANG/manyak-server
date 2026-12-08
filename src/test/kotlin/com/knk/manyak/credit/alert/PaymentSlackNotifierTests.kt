package com.knk.manyak.credit.alert

import com.knk.manyak.auth.dto.AccountProfile
import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.credit.config.CreditProduct
import com.knk.manyak.credit.config.GroblePaymentProperties
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.global.observability.slack.OpsRequestContext
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.RestSlackWebhookTransport
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.TimeUnit

/** PAYMENT 5-4-7 결제, 환불, 환불 번복 알림 형식(5-5-11). 가짜 HTTP 서버로 본문을 받는다. */
class PaymentSlackNotifierTests {
    private val member = UUID.randomUUID()
    private val order = UUID.randomUUID()
    private val accounts = mock(AccountQueryService::class.java).also {
        doReturn(AccountProfile(member, "열두글자를넘는긴닉네임입니다", null)).`when`(it).profileOf(7L)
    }
    private val products = GroblePaymentProperties(listOf(
        CreditProduct("if_1000", 1000, 0, 1000, 1400), CreditProduct("if_2000", 2000, 0, 2000, 2900),
        CreditProduct("if_5000", 5000, 0, 4800, 6700), CreditProduct("if_10000", 10000, 1000, 9600, 13000),
        CreditProduct("if_20000", 20000, 3000, 19000, 26000), CreditProduct("if_50000", 50000, 10000, 47000, 65000),
    ))
    private val slack = OpsSlack(RestSlackWebhookTransport(), "https://admin.test")
    private val link = "<https://admin.test/payments/$order|관리자에서 보기>"
    private val iosRequest = OpsRequestContext("ios", "US", "ko", "1.2.0")

    private fun alert(
        kind: PaymentAlert.Kind = PaymentAlert.Kind.PURCHASE, provider: CreditOrderProvider = CreditOrderProvider.APP_STORE,
        productId: String = "if_10000", price: Long = 13000, amount: Long = 11000, shortfall: Long? = null, sandbox: Boolean = false,
        storeCountry: String? = "KR", request: OpsRequestContext = iosRequest,
    ) = PaymentAlert(kind, order, 7L, provider, productId, price, amount, shortfall, sandbox, storeCountry, request)

    private fun text(alert: PaymentAlert) = PaymentSlackNotifier(slack, accounts, products, "unused").text(alert)

    @Test fun `결제는 사건만 1줄, 닉네임 앞 12자와 기본 수량, 보너스, 가격, 저장한 요청 값과 결제 국가, 주문 링크를 3줄로`() {
        assertThat(text(alert())).isEqualTo(
            "💳 결제\n열두글자를넘는긴닉네임입 | 10,000 이프 +1,000 보너스 | ₩13,000\niOS | KR | ko | 1.2.0 | $link",
        )
        // 웹 주문 생성 요청이 KR이었던 그로블은 스토어 국가가 없어 요청 국가가 결제 국가다.
        assertThat(text(alert(provider = CreditOrderProvider.GROBLE, productId = "if_5000", price = 4800, amount = 5000, storeCountry = null,
            request = OpsRequestContext("web", "KR", "ko", "2026.12.1"))))
            .isEqualTo("💳 결제\n열두글자를넘는긴닉네임입 | 5,000 이프 | ₩4,800\nWeb | KR | ko | 2026.12.1 | $link")
    }

    @Test fun `적립 수량은 주문에 고정한 총량이 기준이고 현재 설정과 다르거나 상품이 없으면 총량만 쓴다`() {
        // 주문 뒤 설정이 바뀌어 if_10000의 기본과 보너스 합(11,000)이 주문 총량과 다르다.
        assertThat(text(alert(amount = 10500)).lines()[1]).isEqualTo("열두글자를넘는긴닉네임입 | 10,500 이프 | ₩13,000")
        assertThat(text(alert(productId = "if_removed", amount = 7000)).lines()[1]).isEqualTo("열두글자를넘는긴닉네임입 | 7,000 이프 | ₩13,000")
        for (provider in CreditOrderProvider.entries) {
            assertThat(text(alert(provider = provider, amount = 10500)).lines()[1]).contains("| 10,500 이프 |")
        }
    }

    @Test fun `요청 값이 없는 주문은 채널로 정한 플랫폼과 스토어 국가를 쓰고 나머지 칸은 -로 채운다`() {
        assertThat(text(alert(provider = CreditOrderProvider.GOOGLE_PLAY, productId = "if_5000", price = 6700, storeCountry = "JP",
            request = OpsRequestContext.NONE)).lines().last()).isEqualTo("Android | JP | - | - | $link")
        assertThat(text(alert(storeCountry = null, request = OpsRequestContext.NONE)).lines().last()).isEqualTo("iOS | - | - | - | $link")
        // 환불과 환불 번복도 저장 플랫폼이 없으면 채널로 정한 플랫폼이다(h-alert 4f4942cf).
        assertThat(text(alert(PaymentAlert.Kind.REFUND, provider = CreditOrderProvider.GOOGLE_PLAY, storeCountry = null,
            request = OpsRequestContext.NONE)).lines().last()).isEqualTo("Android | - | - | - | $link")
        assertThat(text(alert(PaymentAlert.Kind.REINSTATE, storeCountry = null, request = OpsRequestContext.NONE)).lines().last())
            .isEqualTo("iOS | - | - | - | $link")
    }

    @Test fun `Sandbox 주문은 1줄을 테스트 결제로 표시한다`() {
        assertThat(text(alert(sandbox = true)).lines().first()).isEqualTo("🧪 결제(테스트)")
    }

    @Test fun `환불은 회수 수량과 부족분, 환불 번복은 재적립 수량을 싣고 3줄은 주문에 저장한 요청 값이다`() {
        assertThat(text(alert(PaymentAlert.Kind.REFUND, amount = 8000, shortfall = 3000))).isEqualTo(
            "↩️ 환불\n열두글자를넘는긴닉네임입 | 8,000 이프 회수 (부족 3,000) | ₩13,000\niOS | KR | ko | 1.2.0 | $link",
        )
        assertThat(text(alert(PaymentAlert.Kind.REFUND, provider = CreditOrderProvider.GOOGLE_PLAY, amount = 11000, shortfall = 0,
            storeCountry = null, request = OpsRequestContext("android", "JP", "ja", "1.9.2")))).isEqualTo(
            "↩️ 환불\n열두글자를넘는긴닉네임입 | 11,000 이프 회수 | ₩13,000\nAndroid | JP | ja | 1.9.2 | $link",
        )
        assertThat(text(alert(PaymentAlert.Kind.REINSTATE, amount = 8000))).isEqualTo(
            "🔁 환불 번복\n열두글자를넘는긴닉네임입 | 8,000 이프 재적립 | ₩13,000\niOS | KR | ko | 1.2.0 | $link",
        )
    }

    @Test fun `본문에 회원 공개 식별자는 없고 주문 공개 식별자는 링크 경로에만 있다`() {
        val text = text(alert())
        assertThat(text).doesNotContain(member.toString())
        assertThat(text.split(order.toString())).hasSize(2)
    }

    @Test fun `결제 웹훅이 비면 보내지 않고 있으면 가짜 서버에 본문을 보낸다`() {
        MockWebServer().use { server ->
            PaymentSlackNotifier(slack, accounts, products, "").onPaymentAlert(alert())
            assertThat(server.requestCount).isZero()
            server.enqueue(MockResponse().setBody("ok"))
            PaymentSlackNotifier(slack, accounts, products, server.url("/hook").toString()).onPaymentAlert(alert())
            val body = JsonMapper().readTree(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
            assertThat(body["text"].asString()).startsWith("💳 결제\n")
        }
    }

    @Test fun `App Store storefront 세 글자와 Google Play regionCode를 두 글자 국가로 읽는다`() {
        assertThat(PaymentAlerts.appStoreCountry("KOR")).isEqualTo("KR")
        assertThat(PaymentAlerts.appStoreCountry("JPN")).isEqualTo("JP")
        assertThat(listOf("ZZZ", "kor", "", null).map(PaymentAlerts::appStoreCountry)).containsOnlyNulls()
        assertThat(PaymentAlerts.googlePlayCountry("JP")).isEqualTo("JP")
        assertThat(listOf("jp", "JPN", "", null).map(PaymentAlerts::googlePlayCountry)).containsOnlyNulls()
    }
}
