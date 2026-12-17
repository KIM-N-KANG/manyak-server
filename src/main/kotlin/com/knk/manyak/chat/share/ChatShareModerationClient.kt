package com.knk.manyak.chat.share

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.knk.manyak.chat.dto.ChatShareResponse
import com.knk.manyak.global.observability.CorrelationHeaders
import com.knk.manyak.story.submission.ModerationResult
import io.micrometer.observation.ObservationRegistry
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.net.http.HttpClient
import java.time.Duration
import java.util.UUID

/** AI 대화 검수 요청(MODERATION AI 계약 `POST /api/v1/moderation/chat-share`, KNK-2495). 공유 열람 응답과 같은 글이다. */
data class ChatShareModerationRequest(
    val shareId: UUID,
    val storyTitle: String?,
    val prologue: String?,
    val turns: List<Turn>,
) {
    data class Turn(val userInput: String, val aiOutput: String, val reachedEnding: String?)

    companion object {
        fun of(shareId: UUID, content: ChatShareResponse) = ChatShareModerationRequest(
            shareId, content.storyTitle, content.prologue,
            content.turns.map { Turn(it.userInput, it.aiOutput, it.reachedEnding) },
        )
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class ChatShareModerationIssue(val path: String = "", val type: String = "", val rule: String = "", val reason: String = "")

/** AI 응답. 모양은 스토리 검수와 같다. 사유 문장([ChatShareModerationIssue.reason])은 저장하지 않는다. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ChatShareModerationResult(
    val decision: String,
    val issues: List<ChatShareModerationIssue> = emptyList(),
    @JsonProperty("error_code") val errorCode: String? = null,
    @JsonProperty("image_errors") val imageErrors: List<JsonNode> = emptyList(),
) {
    /** 계약 v2를 벗어나면 [ChatShareModerationException]으로 영구 실패 처리한다. */
    fun validated(request: ChatShareModerationRequest): ChatShareModerationResult {
        val valid = imageErrors.isEmpty() && when {
            errorCode != null -> decision == "REJECTED" && errorCode in ERROR_CODES && issues.isEmpty()
            decision == "APPROVED" -> issues.isEmpty()
            decision == "REJECTED" -> issues.isNotEmpty() && issues.all { valid(it, request.turns.size) }
            else -> false
        }
        if (!valid) throw ChatShareModerationException(transient = false, code = "INVALID_RESPONSE")
        return this
    }

    private fun valid(issue: ChatShareModerationIssue, turnCount: Int): Boolean {
        val index = TURN_PATH.matchEntire(issue.path)?.groupValues?.get(1)?.toIntOrNull()
        val pathOk = issue.path in setOf("storyTitle", "prologue") || (index != null && index < turnCount)
        return pathOk && issue.type == "TEXT" && issue.rule in ModerationResult.RULE_CODES && issue.reason.isNotBlank()
    }

    companion object {
        val ERROR_CODES = setOf("MODEL_CALL_FAILED", "INPUT_TOO_LARGE")
        private val TURN_PATH = Regex("""turns\[(0|[1-9]\d*)]\.(userInput|aiOutput|reachedEnding)""")
    }
}

/** 검수 호출 실패. [transient]면 재시도하고 아니면 `FAILED`로 닫는다. [code]는 저장, 로그용 코드라 입력과 응답 본문을 담지 않는다. */
class ChatShareModerationException(val transient: Boolean, val code: String) : RuntimeException(code)

fun interface ChatShareModerationClient {
    fun moderate(request: ChatShareModerationRequest): ChatShareModerationResult
}

/** local, test의 스텁. 언제나 승인한다. */
@Component
@ConditionalOnProperty(name = ["manyak.ai.moderation.stub"], havingValue = "true")
class StubChatShareModerationClient : ChatShareModerationClient {
    override fun moderate(request: ChatShareModerationRequest) = ChatShareModerationResult("APPROVED")
}

@Component
@ConditionalOnProperty(name = ["manyak.ai.moderation.stub"], havingValue = "false", matchIfMissing = true)
class RestChatShareModerationClient(
    @Value("\${manyak.ai.base-url}") baseUrl: String,
    @Value("\${manyak.ai.moderation.chat-share-timeout:180s}") timeout: Duration,
    observationRegistry: ObservationRegistry = ObservationRegistry.NOOP,
    private val mapper: ObjectMapper = jacksonObjectMapper(),
) : ChatShareModerationClient {
    init { require(timeout > Duration.ofSeconds(150)) { "Chat share moderation timeout must exceed 150 seconds" } }
    private val client = RestClient.builder().observationRegistry(observationRegistry).baseUrl(baseUrl)
        .requestFactory(
            JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build(),
            ).apply { setReadTimeout(timeout) },
        ).build()

    override fun moderate(request: ChatShareModerationRequest): ChatShareModerationResult {
        val response = try {
            client.post().uri("/api/v1/moderation/chat-share")
                .headers { headers -> CorrelationHeaders.forwardingHeadersFromMdc().forEach { (name, value) -> headers.set(name, value) } }
                .body(request).retrieve().body(JsonNode::class.java)
        } catch (ex: RestClientResponseException) {
            // 5xx와 404(경로가 없는 이전 AI 버전)는 일시 실패라 재시도 뒤 보류로 닫힌 채 둔다.
            // 그 밖의 4xx(422 형식 오류 등)는 같은 요청이 같은 결과라 영구 실패다.
            val status = ex.statusCode.value()
            throw ChatShareModerationException(transient = status >= 500 || status == 404, code = "HTTP_$status")
        } catch (_: ResourceAccessException) {
            throw ChatShareModerationException(transient = true, code = "MODERATION_UNAVAILABLE")
        } ?: throw ChatShareModerationException(transient = false, code = "INVALID_RESPONSE")
        val result = try {
            mapper.treeToValue(response, ChatShareModerationResult::class.java)
        } catch (_: JacksonException) {
            throw ChatShareModerationException(transient = false, code = "INVALID_RESPONSE")
        }
        return result.validated(request)
    }
}
