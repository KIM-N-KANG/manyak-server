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
    @Test fun `신고는 사유, 신고한 회원 닉네임과 제목 앞 20자, 요청 값과 스토리 상세 링크를 3줄로 보내고 상세는 보내지 않는다`() {
        val reporter = UUID.randomUUID()
        val story = UUID.randomUUID()
        val accounts = mock(AccountQueryService::class.java)
        doReturn(AccountProfile(reporter, "신고한 회원", null)).`when`(accounts).profileOf(3L)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok"))
            SlackStoryReportNotifier(OpsSlack(RestSlackWebhookTransport(), "https://admin.test"), accounts, server.url("/hook").toString())
                .onStoryReported(StoryReportedEvent(
                    reportId = 1, storyPublicId = story.toString(), storyTitle = "스물한 글자가 넘는 아주 긴 <스토리> 제목입니다",
                    reason = StoryReportReason.INAPPROPRIATE, detail = "상세 신고 내용 비공개", createdAt = Instant.now(),
                    reporterUserId = 3L, request = OpsRequestContext("web", "JP", "ja", "2026.12.1"),
                ))
            val text = JsonMapper().readTree(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())["text"].asString()

            assertThat(text).isEqualTo(
                "🚨 신고 | 부적절\n신고한 회원 | 스물한 글자가 넘는 아주 긴 &lt;스토리…\n" +
                    "Web | JP | ja | 2026.12.1 | <https://admin.test/stories/$story|관리자에서 보기>",
            )
            assertThat(text).doesNotContain("상세 신고").doesNotContain(reporter.toString())
        }
    }
}
