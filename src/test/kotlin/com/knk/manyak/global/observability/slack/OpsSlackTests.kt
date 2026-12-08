package com.knk.manyak.global.observability.slack

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.TimeUnit

/** platform 2-2 운영 Slack 알림의 형식과 전송. Slack은 가짜 HTTP 서버로 받는다. */
class OpsSlackTests {
    private lateinit var server: MockWebServer
    private val slack = OpsSlack(RestSlackWebhookTransport(), "https://admin.test/")

    @BeforeEach fun start() { server = MockWebServer().apply { start() } }
    @AfterEach fun stop() { server.shutdown() }

    @Test fun `제목은 굵게 감싸고 멘션은 뒤에 공백 하나로 붙이며 메타는 빈 값을 빼고 쉼표로 잇고 빈 줄은 뺀다`() {
        assertThat(SlackText.title("💳 결제 ₩6,700")).isEqualTo("*💳 결제 ₩6,700*")
        assertThat(SlackText.title("🚨 신고", "<@U000TEST>")).isEqualTo("*🚨 신고* <@U000TEST>")
        assertThat(SlackText.meta("닉", "iOS", null, "", "<v>", first = "시도 3회", link = "<l|x>"))
            .isEqualTo("시도 3회, 닉, iOS, &lt;v&gt;, <l|x>")
        assertThat(SlackText.meta(null, OpsRequestContext("web", "JP", "ja", null))).isEqualTo("Web, JP, ja")
        assertThat(SlackText.meta(null, OpsRequestContext.NONE)).isEmpty()
        assertThat(SlackText.message("*💬 피드백*", "", "> 본문")).isEqualTo("*💬 피드백*\n> 본문")
        assertThat(SlackText.message("*🚀*", "")).isEqualTo("*🚀*")
    }

    @Test fun `멘션은 설정의 쉼표 구분 ID를 공백과 빈 항목을 빼고 잇고 설정이 비면 빈 문자열이다`() {
        assertThat(OpsSlack(RestSlackWebhookTransport(), "https://admin.test", " U000TEST1 ,,U000TEST2, ").mention)
            .isEqualTo("<@U000TEST1> <@U000TEST2>")
        assertThat(OpsSlack(RestSlackWebhookTransport(), "https://admin.test", " ").mention).isEmpty()
        assertThat(slack.mention).isEmpty()
    }

    @Test fun `멘션은 U나 W로 시작하는 대문자와 숫자의 사용자 ID만 받고 방송 멘션과 소문자 등 나머지는 버린다`() {
        assertThat(OpsSlack(RestSlackWebhookTransport(), "https://admin.test", "U123> <!channel,<!here>,u000test,U000-TEST,W000TEST,U,U000TEST").mention)
            .isEqualTo("<@W000TEST> <@U000TEST>")
        assertThat(OpsSlack(RestSlackWebhookTransport(), "https://admin.test", "U123> <!channel,<!here>,@channel").mention).isEmpty()
    }

    @Test fun `사용자 값은 Slack 특수 문자를 바꾸고 닉네임은 앞 12자, 긴 글은 자르고 말줄임표를 붙인다`() {
        assertThat(SlackText.escape("<!channel> & <https://x|y>")).isEqualTo("&lt;!channel&gt; &amp; &lt;https://x|y&gt;")
        assertThat(SlackText.nickname("가나다라마바사아자차카타파하")).isEqualTo("가나다라마바사아자차카타")
        assertThat(SlackText.nickname("<b>")).isEqualTo("&lt;b&gt;")
        assertThat(SlackText.nickname(null)).isNull()
        assertThat(SlackText.excerpt("일이삼사오", 3)).isEqualTo("일이삼…")
        assertThat(SlackText.excerpt("일이삼", 3)).isEqualTo("일이삼")
        assertThat(SlackText.excerpt("한\n줄\r\n<", 10)).isEqualTo("한 줄 &lt;")
        assertThat(SlackText.won(6700)).isEqualTo("₩6,700")
        assertThat(SlackText.won(1000000)).isEqualTo("₩1,000,000")
    }

    @Test fun `인용 블록은 본문 전체를 자르지 않고 줄마다 인용 표시를 붙이며 CRLF와 CR도 줄로 나누고 특수 문자를 바꾼다`() {
        assertThat(SlackText.quote("한 줄")).isEqualTo("> 한 줄")
        assertThat(SlackText.quote("첫째\r\n<둘째>\r셋 & 넷\n")).isEqualTo("> 첫째\n> &lt;둘째&gt;\n> 셋 &amp; 넷\n> ")
        val long = "가".repeat(2000)
        assertThat(SlackText.quote(long)).isEqualTo("> $long")
    }

    @Test fun `자르는 끝이 서로게이트 쌍 사이에 걸리면 그 쌍을 통째로 빼고 UTF-16 상한은 지킨다`() {
        // 11자 뒤 이모지(2 유닛): 12 유닛에서 자르면 쌍 사이라 이모지를 뺀다.
        assertThat(SlackText.nickname("가나다라마바사아자차카😀끝")).isEqualTo("가나다라마바사아자차카")
        assertThat(SlackText.nickname("가나다라마바사아자차😀끝")).isEqualTo("가나다라마바사아자차😀")
        assertThat(SlackText.excerpt("일이😀삼", 3)).isEqualTo("일이…")
        assertThat(SlackText.excerpt("일😀삼사", 3)).isEqualTo("일😀…")
        assertThat(SlackText.excerpt("😀😀", 3)).isEqualTo("😀…")
        for (text in listOf(SlackText.nickname("가나다라마바사아자차카😀끝")!!, SlackText.excerpt("일이😀삼", 3))) {
            // 짝 없는 서로게이트는 코드 포인트로 읽으면 D800~DFFF로 남는다.
            assertThat(text.codePoints().noneMatch { it in 0xD800..0xDFFF }).isTrue()
        }
    }

    @Test fun `플랫폼 판정값을 iOS, Android, Web으로 표시하고 모르면 뺀다`() {
        assertThat(listOf("ios", "android", "web", "unknown", null).map(SlackText::platform)).containsExactly("iOS", "Android", "Web", null, null)
    }

    @Test fun `관리자 링크는 기준 주소와 화면 경로를 Slack 링크 문법으로 잇는다`() {
        assertThat(slack.adminLink("/payments/abc")).isEqualTo("<https://admin.test/payments/abc|관리자에서 보기>")
    }

    @Test fun `웹훅에 text 하나만 담은 JSON을 POST한다`() {
        server.enqueue(MockResponse().setBody("ok"))

        slack.send(server.url("/hook").toString(), "결제", "본문\n둘째 줄")

        val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertThat(request.method).isEqualTo("POST")
        assertThat(request.getHeader("Content-Type")).contains("application/json")
        val body = JsonMapper().readTree(request.body.readUtf8())
        assertThat(body.propertyNames()).containsExactly("text")
        assertThat(body["text"].asString()).isEqualTo("본문\n둘째 줄")
    }

    @Test fun `웹훅이 비면 보내지 않고, 5xx와 연결 실패는 던지지 않고 WARN에 웹훅 주소를 남기지 않는다`() {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger(OpsSlack::class.java) as Logger
        logger.addAppender(appender)
        try {
            slack.send(" ", "결제", "본문")
            assertThat(server.requestCount).isZero()

            server.enqueue(MockResponse().setResponseCode(500))
            val url = server.url("/secret-token").toString()
            slack.send(url, "결제", "본문")
            server.shutdown()
            slack.send(url, "결제", "본문")

            val warnings = appender.list.filter { it.level.levelStr == "WARN" }.map { it.formattedMessage }
            assertThat(warnings).hasSize(2).allSatisfy {
                assertThat(it).contains("결제 Slack 알림").doesNotContain("secret-token")
            }
        } finally {
            logger.detachAppender(appender)
        }
    }
}
