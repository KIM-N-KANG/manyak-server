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
    private val slack = OpsSlack(RestSlackWebhookTransport(), "https://admin.test", "U000TEST")

    @Test fun `보류 웹훅은 굵은 제목에 종류와 사유, 뒤에 담당자 멘션, 메타에 시도 횟수와 접수 요청 때 저장한 값, 끝에 제출본 상세 링크를 담는다`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok"))
            val id = UUID.randomUUID()
            SlackSubmissionHeldNotifier(slack, server.url("/hook").toString())
                .onHeld(SubmissionHeld(id, SubmissionKind.CREATE, "MODEL_CALL_FAILED", 3, OpsRequestContext("android", "KR", "ko", "1.9.2")))
            val body = JsonMapper().readTree(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals(setOf("text"), body.properties().map { it.key }.toSet())
            assertEquals(
                "*⏸️ 검수 보류 생성 MODEL_CALL_FAILED* <@U000TEST>\n시도 3회, Android, KR, ko, 1.9.2, <https://admin.test/moderation/submissions/$id|관리자에서 보기>",
                body["text"].asString(),
            )
        }
    }

    @Test fun `멘션 설정이 비면 멘션 없이 보내고 저장한 요청 값이 없으면 메타에서 뺀다`() {
        val id = UUID.randomUUID()
        assertEquals(
            "*⏸️ 검수 보류 수정 &lt;사유&gt;*\n시도 1회, <https://admin.test/moderation/submissions/$id|관리자에서 보기>",
            SlackSubmissionHeldNotifier(OpsSlack(RestSlackWebhookTransport(), "https://admin.test"), "unused")
                .text(SubmissionHeld(id, SubmissionKind.UPDATE, "<사유>", 1)),
        )
    }

    @Test fun `제목의 제출 종류는 생성, 수정, 공개 검수로 표기한다`() {
        // MODERATION 5-4-7 보류 알림 {제출 종류}, PUBLISH는 4-2의 간편 제작 공개 검수(KNK-2478).
        val notifier = SlackSubmissionHeldNotifier(OpsSlack(RestSlackWebhookTransport(), "https://admin.test"), "unused")
        val labels = SubmissionKind.entries.associateWith { kind ->
            notifier.text(SubmissionHeld(UUID.randomUUID(), kind, "R", 1)).substringAfter("검수 보류 ").substringBefore(" R*")
        }
        assertEquals(mapOf(SubmissionKind.CREATE to "생성", SubmissionKind.UPDATE to "수정", SubmissionKind.PUBLISH to "공개 검수"), labels)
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
