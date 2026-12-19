package com.knk.manyak.chat.share

import com.knk.manyak.chat.dto.ChatShareResponse
import com.knk.manyak.chat.dto.ChatShareTurnResponse
import com.knk.manyak.chat.service.RealtimeImageMarkers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** AI 대화 검수 계약 v2(KNK-2495)와 공유 검수 글 규칙(KNK-2500, CHAT BACKEND 4-1-9, 4-1-10). */
class ChatShareModerationContractTests {
    private val shareId = UUID.fromString("00000000-0000-4000-8000-000000000001")

    private fun request(turns: Int = 1) = ChatShareModerationRequest(
        shareId, "제목", "프롤로그", List(turns) { ChatShareModerationRequest.Turn("입력 $it", "출력 $it", null) },
    )

    private fun client(server: MockWebServer) = RestChatShareModerationClient(server.url("/").toString(), Duration.ofSeconds(180))

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun `camelCase 요청을 chat-share 경로로 보내고 snake_case 승인 응답을 읽는다`() {
        MockWebServer().use { server ->
            server.enqueue(json("""{"decision":"APPROVED","issues":[],"error_code":null,"image_errors":[]}"""))
            val result = client(server).moderate(request())
            assertThat(result.decision).isEqualTo("APPROVED")
            val sent = server.takeRequest()
            assertThat(sent.path).isEqualTo("/api/v1/moderation/chat-share")
            val body = JsonMapper().readTree(sent.body.readUtf8())
            assertThat(body.path("shareId").asString()).isEqualTo(shareId.toString())
            assertThat(body.path("storyTitle").asString()).isEqualTo("제목")
            assertThat(body.path("turns").path(0).path("userInput").asString()).isEqualTo("입력 0")
            assertThat(body.path("turns").path(0).has("reachedEnding")).isTrue()
        }
    }

    @Test
    fun `허용 경로의 TEXT 반려는 받아들이고 범위 밖 경로와 IMAGE와 모르는 규칙은 영구 실패다`() {
        fun issue(path: String, type: String = "TEXT", rule: String = "DRUGS") =
            ChatShareModerationResult("REJECTED", listOf(ChatShareModerationIssue(path, type, rule, "사유")))
        val req = request(turns = 2)
        listOf("storyTitle", "prologue", "turns[0].userInput", "turns[1].aiOutput", "turns[1].reachedEnding").forEach {
            assertThat(issue(it).validated(req).issues.single().path).isEqualTo(it)
        }
        listOf(issue("turns[2].aiOutput"), issue("turns[01].aiOutput"), issue("shareId"), issue("prologue", type = "IMAGE"),
            issue("prologue", rule = "UNKNOWN"), ChatShareModerationResult("REJECTED")).forEach { invalid ->
            assertThatThrownBy { invalid.validated(req) }.isInstanceOfSatisfying(ChatShareModerationException::class.java) {
                assertThat(it.transient).isFalse()
            }
        }
    }

    @Test
    fun `오류 코드가 있으면 issues와 image_errors가 비어야 하고 모르는 오류 코드는 영구 실패다`() {
        assertThat(ChatShareModerationResult("REJECTED", errorCode = "MODEL_CALL_FAILED").validated(request()).errorCode).isEqualTo("MODEL_CALL_FAILED")
        assertThat(ChatShareModerationResult("REJECTED", errorCode = "INPUT_TOO_LARGE").validated(request()).errorCode).isEqualTo("INPUT_TOO_LARGE")
        listOf(
            ChatShareModerationResult("REJECTED", errorCode = "IMAGE_INVALID"),
            ChatShareModerationResult("REJECTED", listOf(ChatShareModerationIssue("prologue", "TEXT", "DRUGS", "사유")), "MODEL_CALL_FAILED"),
            ChatShareModerationResult("APPROVED", errorCode = "MODEL_CALL_FAILED"),
        ).forEach { invalid -> assertThatThrownBy { invalid.validated(request()) }.isInstanceOf(ChatShareModerationException::class.java) }
    }

    @Test
    fun `5xx와 404와 연결 실패는 일시 실패, 422는 영구 실패다`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503))
            // 경로가 없는 이전 AI 버전. 재시도 뒤 보류로 닫힌 채 둔다.
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(422))
            assertThatThrownBy { client(server).moderate(request()) }.isInstanceOfSatisfying(ChatShareModerationException::class.java) {
                assertThat(it.transient).isTrue()
                assertThat(it.code).isEqualTo("HTTP_503")
            }
            assertThatThrownBy { client(server).moderate(request()) }.isInstanceOfSatisfying(ChatShareModerationException::class.java) {
                assertThat(it.transient).isTrue()
                assertThat(it.code).isEqualTo("HTTP_404")
            }
            assertThatThrownBy { client(server).moderate(request()) }.isInstanceOfSatisfying(ChatShareModerationException::class.java) {
                assertThat(it.transient).isFalse()
            }
        }
        val closed = MockWebServer().apply { start() }
        val url = closed.url("/").toString()
        closed.shutdown()
        assertThatThrownBy { RestChatShareModerationClient(url, Duration.ofSeconds(180)).moderate(request()) }
            .isInstanceOfSatisfying(ChatShareModerationException::class.java) { assertThat(it.transient).isTrue() }
    }

    @Test
    fun `글자 수는 코드 포인트로 제목 프롤로그와 턴의 세 글을 더하고 300턴과 250000자를 넘으면 상한 초과다`() {
        fun content(title: String = "", turns: List<ChatShareTurnResponse> = emptyList()) =
            ChatShareResponse("id", "story", title, "", turns)
        fun turn(input: String, output: String = "", ending: String? = null) = ChatShareTurnResponse(input, output, ending, Instant.EPOCH)
        // 이모지 하나는 UTF-16 두 칸이지만 코드 포인트 하나다.
        assertThat(ChatShareReviewContent.codePoints(content("😀", listOf(turn("가", "나", "다"))))).isEqualTo(4)
        assertThat(ChatShareReviewContent.exceedsLimit(content(turns = List(300) { turn("") }))).isFalse()
        assertThat(ChatShareReviewContent.exceedsLimit(content(turns = List(301) { turn("") }))).isTrue()
        assertThat(ChatShareReviewContent.exceedsLimit(content("😀".repeat(250_000)))).isFalse()
        assertThat(ChatShareReviewContent.exceedsLimit(content("😀".repeat(250_000), listOf(turn("a"))))).isTrue()
    }

    @Test
    fun `해시는 턴의 입력과 출력만 보고 경계가 다른 글을 구분한다`() {
        fun turn(input: String, output: String, ending: String? = null) = ChatShareTurnResponse(input, output, ending, Instant.EPOCH)
        val base = ChatShareReviewContent.hash(listOf(turn("ab", "c")))
        assertThat(ChatShareReviewContent.hash(listOf(turn("ab", "c", "엔딩")))).isEqualTo(base)
        assertThat(ChatShareReviewContent.hash(listOf(turn("a", "bc")))).isNotEqualTo(base)
        assertThat(ChatShareReviewContent.hash(emptyList())).hasSize(64)
    }

    @Test
    fun `실시간 이미지 마커만 빼고 인물 이미지 마커는 둔다`() {
        val text = "첫 줄\n[[https://cdn.test/chat-images/abc/1-x.webp]]\n둘째 줄 [[https://cdn.test/chat-images/abc/2.webp]]끝\n[[https://cdn.test/characters/a.webp]]"
        assertThat(RealtimeImageMarkers.strip(text))
            .isEqualTo("첫 줄\n둘째 줄 끝\n[[https://cdn.test/characters/a.webp]]")
        assertThat(RealtimeImageMarkers.strip("마커 없음")).isEqualTo("마커 없음")
    }
}
