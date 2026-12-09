package com.knk.manyak.story.report

import com.knk.manyak.auth.dto.AccountProfile
import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.global.observability.slack.OpsRequestContext
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.RestSlackWebhookTransport
import com.knk.manyak.story.dto.StoryReportReason
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

/** STORY 5-5 신고 Slack 형식. 가짜 HTTP 서버로 본문을 받는다. */
class SlackStoryReportNotifierTests {
    private val reporter = UUID.randomUUID()
    private val story = UUID.randomUUID()
    private val accounts = mock(AccountQueryService::class.java).also {
        doReturn(AccountProfile(reporter, "신고한 회원", null)).`when`(it).profileOf(3L)
    }

    private fun event(title: String = "스물한 글자가 넘는 아주 긴 <스토리> 제목입니다", request: OpsRequestContext = OpsRequestContext("web", "JP", "ja", "2026.12.1")) =
        StoryReportedEvent(
            reportId = 1, storyPublicId = story.toString(), storyTitle = title, reason = StoryReportReason.INAPPROPRIATE,
            detail = "상세 신고 내용 비공개", createdAt = Instant.now(), reporterUserId = 3L, request = request,
        )

    private fun notifier(mentionUserIds: String, webhookUrl: String = "unused") =
        SlackStoryReportNotifier(OpsSlack(RestSlackWebhookTransport(), "https://admin.test", mentionUserIds), accounts, webhookUrl)

    @Test fun `신고는 굵은 제목에 사유와 제목 앞 20자, 뒤에 담당자 멘션, 메타에 닉네임과 요청 값, 끝에 스토리 상세 링크를 싣고 상세는 보내지 않는다`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok"))
            notifier("U000TEST1,U000TEST2", server.url("/hook").toString()).onStoryReported(event())
            val text = JsonMapper().readTree(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())["text"].asString()

            assertThat(text).isEqualTo(
                "*🚨 신고 부적절 \"스물한 글자가 넘는 아주 긴 &lt;스토리…\"* <@U000TEST1> <@U000TEST2>\n" +
                    "신고한 회원, Web, JP, ja, 2026.12.1, <https://admin.test/stories/$story|관리자에서 보기>",
            )
            assertThat(text).doesNotContain("상세 신고").doesNotContain(reporter.toString()).doesNotContain("@channel")
        }
    }

    @Test fun `멘션 설정이 비면 멘션 없이 보내고 짧은 제목은 자르지 않으며 요청 값이 없으면 메타에서 뺀다`() {
        assertThat(notifier("").text(event(title = "짧은 제목", request = OpsRequestContext.NONE))).isEqualTo(
            "*🚨 신고 부적절 \"짧은 제목\"*\n신고한 회원, <https://admin.test/stories/$story|관리자에서 보기>",
        )
    }
}
