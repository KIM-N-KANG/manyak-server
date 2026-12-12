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
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.io.ClassPathResource
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.TimeUnit

/** PAYMENT 5-4-7 결제, 환불, 환불 번복 알림 형식(5-5-11). 가짜 HTTP 서버로 본문을 받는다. */
class PaymentSlackNotifierTests {
    private val member = UUID.randomUUID()
    private val accounts = mock(AccountQueryService::class.java).also {
        doReturn(AccountProfile(member, "열두글자를넘는긴닉네임입니다", null)).`when`(it).profileOf(7L)
    }
    private val products = GroblePaymentProperties(listOf(
        CreditProduct("if_1000", 1000, 0, 1000, 1400), CreditProduct("if_2000", 2000, 0, 2000, 2900),
        CreditProduct("if_5000", 5000, 0, 4800, 6700), CreditProduct("if_10000", 10000, 1000, 9600, 13000),
        CreditProduct("if_20000", 20000, 3000, 19000, 26000), CreditProduct("if_50000", 50000, 10000, 47000, 65000),
    ))
    private val slack = OpsSlack(RestSlackWebhookTransport(), "https://admin.test", "U000TEST")
    private val nick = "열두글자를넘는긴닉네임입"
    private val iosRequest = OpsRequestContext("ios", "US", "ko", "1.2.0")

    private fun alert(
        kind: PaymentAlert.Kind = PaymentAlert.Kind.PURCHASE, provider: CreditOrderProvider = CreditOrderProvider.APP_STORE,
        productId: String = "if_10000", price: Long = 13000, amount: Long = 11000, shortfall: Long? = null, sandbox: Boolean = false,
        storeCountry: String? = "KR", request: OpsRequestContext = iosRequest,
    ) = PaymentAlert(kind, 7L, provider, productId, price, amount, shortfall, sandbox, storeCountry, request)

    private fun text(alert: PaymentAlert) = PaymentSlackNotifier(slack, accounts, products, "unused").text(alert)

    @Test fun `결제는 굵은 제목에 가격과 기본 수량, 보너스, 메타에 닉네임 앞 12자와 저장한 요청 값, 결제 국가를 싣고 링크와 멘션은 없다`() {
        assertThat(text(alert())).isEqualTo("*💳 결제 ₩13,000 10,000 이프 +1,000 이프*\n$nick, iOS, KR, ko, 1.2.0")
        // 웹 주문 생성 요청이 KR이었던 그로블은 스토어 국가가 없어 요청 국가가 결제 국가다. 보너스가 없으면 생략한다.
        assertThat(text(alert(provider = CreditOrderProvider.GROBLE, productId = "if_5000", price = 4800, amount = 5000, storeCountry = null,
            request = OpsRequestContext("web", "KR", "ko", "2026.12.1"))))
            .isEqualTo("*💳 결제 ₩4,800 5,000 이프*\n$nick, Web, KR, ko, 2026.12.1")
    }

    @Test fun `적립 수량은 주문에 고정한 총량이 기준이고 현재 설정과 다르거나 상품이 없으면 총량만 쓴다`() {
        // 주문 뒤 설정이 바뀌어 if_10000의 기본과 보너스 합(11,000)이 주문 총량과 다르다.
        assertThat(text(alert(amount = 10500)).lines()[0]).isEqualTo("*💳 결제 ₩13,000 10,500 이프*")
        assertThat(text(alert(productId = "if_removed", amount = 7000)).lines()[0]).isEqualTo("*💳 결제 ₩13,000 7,000 이프*")
        for (provider in CreditOrderProvider.entries) {
            assertThat(text(alert(provider = provider, amount = 10500)).lines()[0]).endsWith(" 10,500 이프*")
        }
    }

    @Test fun `application yml의 상품 6종은 앱 이프 충전 화면의 상품명대로 쓴다`() {
        val yml = YamlPropertySourceLoader().load("application", ClassPathResource("application.yml")).first()
        val configured = Binder(ConfigurationPropertySources.from(yml).filterNotNull()).bind("manyak.payment.groble", GroblePaymentProperties::class.java).get()
        val notifier = PaymentSlackNotifier(slack, accounts, configured, "unused")
        val titles = configured.products.map {
            notifier.text(alert(productId = it.id, price = it.appPriceKrw, amount = it.totalCredits)).lines()[0]
        }
        assertThat(titles).containsExactly(
            "*💳 결제 ₩2,800 2,000 이프*",
            "*💳 결제 ₩6,700 4,800 이프 +200 이프*",
            "*💳 결제 ₩13,200 9,400 이프 +600 이프*",
            "*💳 결제 ₩38,500 27,500 이프 +2,500 이프*",
            "*💳 결제 ₩63,000 45,000 이프 +5,000 이프*",
            "*💳 결제 ₩123,000 88,000 이프 +12,000 이프*",
        )
    }

    @Test fun `요청 값이 없는 주문은 채널로 정한 플랫폼과 스토어 국가만 쓰고 없는 값은 뺀다`() {
        assertThat(text(alert(provider = CreditOrderProvider.GOOGLE_PLAY, productId = "if_5000", price = 6700, storeCountry = "JP",
            request = OpsRequestContext.NONE)).lines().last()).isEqualTo("$nick, Android, JP")
        assertThat(text(alert(provider = CreditOrderProvider.GOOGLE_PLAY, storeCountry = null, request = OpsRequestContext.NONE)).lines().last())
            .isEqualTo("$nick, Android")
        // 환불과 환불 번복도 저장 플랫폼이 없으면 채널로 정한 플랫폼이다.
        assertThat(text(alert(PaymentAlert.Kind.REFUND, provider = CreditOrderProvider.GROBLE, storeCountry = null,
            request = OpsRequestContext.NONE)).lines().last()).isEqualTo("$nick, Web")
        assertThat(text(alert(PaymentAlert.Kind.REINSTATE, storeCountry = null, request = OpsRequestContext.NONE)).lines().last())
            .isEqualTo("$nick, iOS")
    }

    @Test fun `Sandbox 주문은 제목을 테스트 결제로 표시한다`() {
        assertThat(text(alert(sandbox = true)).lines().first()).isEqualTo("*🧪 결제(테스트) ₩13,000 10,000 이프 +1,000 이프*")
    }

    @Test fun `환불은 회수 수량과 부족분, 환불 번복은 재적립 수량을 제목에 싣고 메타는 주문에 저장한 요청 값이다`() {
        assertThat(text(alert(PaymentAlert.Kind.REFUND, amount = 8000, shortfall = 3000)))
            .isEqualTo("*↩️ 환불 ₩13,000 8,000 이프 회수 (부족 3,000)*\n$nick, iOS, KR, ko, 1.2.0")
        assertThat(text(alert(PaymentAlert.Kind.REFUND, provider = CreditOrderProvider.GOOGLE_PLAY, amount = 11000, shortfall = 0,
            storeCountry = null, request = OpsRequestContext("android", "JP", "ja", "1.9.2"))))
            .isEqualTo("*↩️ 환불 ₩13,000 11,000 이프 회수*\n$nick, Android, JP, ja, 1.9.2")
        assertThat(text(alert(PaymentAlert.Kind.REINSTATE, amount = 8000)))
            .isEqualTo("*🔁 환불 번복 ₩13,000 8,000 이프 재적립*\n$nick, iOS, KR, ko, 1.2.0")
    }

    @Test fun `본문에 회원 공개 식별자와 관리자 링크, 멘션이 없다`() {
        assertThat(text(alert())).doesNotContain(member.toString()).doesNotContain("admin.test").doesNotContain("<@")
    }

    @Test fun `결제 웹훅이 비면 보내지 않고 있으면 가짜 서버에 본문을 보낸다`() {
        MockWebServer().use { server ->
            PaymentSlackNotifier(slack, accounts, products, "").onPaymentAlert(alert())
            assertThat(server.requestCount).isZero()
            server.enqueue(MockResponse().setBody("ok"))
            PaymentSlackNotifier(slack, accounts, products, server.url("/hook").toString()).onPaymentAlert(alert())
            val body = JsonMapper().readTree(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
            assertThat(body["text"].asString()).startsWith("*💳 결제 ")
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
