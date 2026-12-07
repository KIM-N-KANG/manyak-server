package com.knk.manyak.story.submission

import com.knk.manyak.global.observability.slack.OpsRequestContext
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.RestSlackWebhookTransport
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.TimeUnit

/** MODERATION 5-5 보류 알림. 가짜 HTTP 서버로 본문을 받는다. */
class SlackSubmissionHeldNotifierTests {
    private val slack = OpsSlack(RestSlackWebhookTransport(), "https://admin.test")

    @Test fun `보류 웹훅은 종류, 사유와 시도 횟수, 접수 요청 때 저장한 값과 제출본 상세 링크를 3줄로 담는다`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok"))
            val id = UUID.randomUUID()
            SlackSubmissionHeldNotifier(slack, server.url("/hook").toString())
                .onHeld(SubmissionHeld(id, SubmissionKind.CREATE, "MODEL_CALL_FAILED", 3, OpsRequestContext("android", "KR", "ko", "1.9.2")))
            val body = JsonMapper().readTree(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals(setOf("text"), body.properties().map { it.key }.toSet())
            assertEquals(
                "⏸️ 검수 보류 | 생성\n사유 MODEL_CALL_FAILED | 시도 3회\nAndroid | KR | ko | 1.9.2 | <https://admin.test/moderation/submissions/$id|관리자에서 보기>",
                body["text"].asString(),
            )
        }
    }

    @Test fun `미설정과 웹훅 실패는 보류 처리를 깨지 않는다`() {
        val event = SubmissionHeld(UUID.randomUUID(), SubmissionKind.UPDATE, "MODERATION_UNAVAILABLE", 3)
        assertDoesNotThrow { SlackSubmissionHeldNotifier(slack, "").onHeld(event) }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500))
            assertDoesNotThrow { SlackSubmissionHeldNotifier(slack, server.url("/hook").toString()).onHeld(event) }
        }
    }
}
