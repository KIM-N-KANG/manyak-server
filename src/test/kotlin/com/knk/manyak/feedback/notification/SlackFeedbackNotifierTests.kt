package com.knk.manyak.feedback.notification

import com.knk.manyak.auth.dto.AccountProfile
import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.feedback.dto.Platform
import com.knk.manyak.feedback.event.FeedbackCreatedEvent
import com.knk.manyak.global.observability.slack.OpsRequestContext
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.RestSlackWebhookTransport
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

/** CHAT 5-4-9 피드백 Slack 알림과 5-5 피드백 Slack 형식(본문 전체 인용). 가짜 HTTP 서버로 본문을 받는다. */
class SlackFeedbackNotifierTests {
    private lateinit var server: MockWebServer
    private val member = UUID.randomUUID()
    private val accounts = mock(AccountQueryService::class.java).also {
        doReturn(AccountProfile(member, "가나다라마바사아자차카타파하", null)).`when`(it).profileOf(7L)
    }
    private val slack = OpsSlack(RestSlackWebhookTransport(), "https://admin.test")

    @BeforeEach fun start() { server = MockWebServer().apply { start() } }
    @AfterEach fun stop() { server.shutdown() }

    private fun event(
        body: String = "진행 중 버그가 있어요.", userId: Long? = 7L, appVersion: String? = "1.2.0", headerVersion: String? = null,
    ) = FeedbackCreatedEvent(
        id = 42, body = body, email = "user@example.com", platform = Platform.IOS, appVersion = appVersion,
        createdAt = Instant.parse("2026-12-08T00:00:00Z"), userId = userId, request = OpsRequestContext("ios", "KR", "ko", headerVersion),
    )

    private fun send(event: FeedbackCreatedEvent): String {
        server.enqueue(MockResponse().setBody("ok"))
        SlackFeedbackNotifier(slack, accounts, server.url("/hook").toString()).notifyCreated(event)
        return JsonMapper().readTree(requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())["text"].asString()
    }

    @Test fun `회원 피드백은 닉네임 앞 12자 다음 줄부터 본문 전체를 줄마다 인용하고 공통 칸과 회원 상세 링크를 보낸다`() {
        val text = send(event(body = "첫 줄입니다\n둘째 줄은 이렇게 길게 이어져서 서른 글자를 훌쩍 넘어가도 자르지 않습니다\n\n빈 줄 다음 넷째 줄"))

        assertThat(text).isEqualTo(
            "💬 피드백\n" +
                "가나다라마바사아자차카타\n" +
                "> 첫 줄입니다\n" +
                "> 둘째 줄은 이렇게 길게 이어져서 서른 글자를 훌쩍 넘어가도 자르지 않습니다\n" +
                "> \n" +
                "> 빈 줄 다음 넷째 줄\n" +
                "iOS | KR | ko | 1.2.0 | <https://admin.test/members/$member|관리자에서 보기>",
        )
    }

    @Test fun `이메일이 있어도 알림에 넣지 않는다`() {
        assertThat(send(event())).doesNotContain("user@example.com").doesNotContain("@")
    }

    @Test fun `게스트 피드백은 닉네임 줄 없이 인용 블록과 공통 칸이고 링크 칸은 -, 버전은 앱 버전 헤더가 본문 값보다 먼저다`() {
        assertThat(send(event(userId = null, appVersion = null))).isEqualTo("💬 피드백\n> 진행 중 버그가 있어요.\niOS | KR | ko | - | -")
        assertThat(send(event(userId = null, headerVersion = "1.3.0")).lines().last()).isEqualTo("iOS | KR | ko | 1.3.0 | -")
    }

    @Test fun `여러 줄 본문과 앱 버전의 Slack 특수 문자를 줄마다 바꿔 보낸다`() {
        val text = send(event(body = "<!channel> & x\r\n둘째 <@U123>\r셋째 >", appVersion = "<1>"))

        assertThat(text.lines().drop(2).dropLast(1)).containsExactly(
            "> &lt;!channel&gt; &amp; x",
            "> 둘째 &lt;@U123&gt;",
            "> 셋째 &gt;",
        )
        assertThat(text).contains("| &lt;1&gt; |").doesNotContain("<!channel>").doesNotContain("<@U123>")
    }

    @Test fun `웹훅이 비면 보내지 않고 5xx도 피드백 등록에 던지지 않는다`() {
        SlackFeedbackNotifier(slack, accounts, "").notifyCreated(event())
        assertThat(server.requestCount).isZero()
        server.enqueue(MockResponse().setResponseCode(500))
        SlackFeedbackNotifier(slack, accounts, server.url("/hook").toString()).notifyCreated(event())
        assertThat(server.takeRequest(2, TimeUnit.SECONDS)).isNotNull()
    }
}
