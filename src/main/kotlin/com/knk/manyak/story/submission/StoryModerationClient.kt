package com.knk.manyak.story.submission

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.knk.manyak.global.observability.CorrelationHeaders
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import org.springframework.http.client.JdkClientHttpRequestFactory
import io.micrometer.observation.ObservationRegistry
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.core.JacksonException
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.net.http.HttpClient
import java.time.Duration

@JsonIgnoreProperties(ignoreUnknown = true)
data class ModerationImageError(val path: String, @JsonProperty("error_code") val errorCode: String)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ModerationResult(
    val decision: String,
    val issues: List<ModerationIssue>,
    @JsonProperty("error_code") val errorCode: String?,
    @JsonProperty("image_errors") val imageErrors: List<ModerationImageError> = emptyList(),
) {
    fun validated(input: JsonNode): ModerationResult = try {
        validate(input)
    } catch (_: IllegalArgumentException) {
        // 응답 자체는 채택하지 않더라도 사용자 수정 사유를 일시 장애로 바꾸어 반복하지 않는다.
        throw InvalidModerationResponse(retryAllowed(issues.isNotEmpty(), errorCode, imageErrors.map { it.errorCode }))
    }

    private fun validate(input: JsonNode): ModerationResult {
        require(decision in setOf("APPROVED", "REJECTED"))
        require(errorCode == null || errorCode in IMAGE_ERROR_PRIORITY || errorCode == "MODEL_CALL_FAILED")
        require(when {
            decision == "APPROVED" -> issues.isEmpty() && errorCode == null && imageErrors.isEmpty()
            imageErrors.isNotEmpty() -> errorCode == IMAGE_ERROR_PRIORITY.firstOrNull { code -> imageErrors.any { it.errorCode == code } }
            errorCode == "MODEL_CALL_FAILED" -> issues.isEmpty()
            else -> errorCode == null && issues.isNotEmpty()
        })
        val paths = mutableMapOf<String, String>()
        fun collect(node: JsonNode, path: String) {
            when {
                node.isObject -> node.properties().forEach { (key, value) ->
                    if (path.isNotEmpty() || key !in setOf("submissionId", "storyId")) collect(value, if (path.isEmpty()) key else "$path.$key")
                }
                node.isArray -> node.forEachIndexed { index, value -> collect(value, "$path[$index]") }
                node.isString -> paths[path] = if (path == "thumbnailUrl" || CHARACTER_IMAGE_PATH.matches(path)) "IMAGE" else "TEXT"
            }
        }
        collect(input, "")
        require(issues.all { paths[it.path] == it.type && it.rule in RULE_CODES && it.reason.isNotBlank() })
        require(imageErrors.all { paths[it.path] == "IMAGE" && it.errorCode in IMAGE_ERROR_PRIORITY })
        require(imageErrors.map { it.path }.distinct().size == imageErrors.size)
        return this
    }

    companion object {
        private val IMAGE_ERROR_PRIORITY = listOf("IMAGE_INVALID", "IMAGE_UNREADABLE", "IMAGE_DOWNLOAD_FAILED")
        private val CHARACTER_IMAGE_PATH = Regex("""characters\[\d+]\.images\[\d+]\.imageUrl""")
        // MODERATION BACKEND 4-2 계약의 응답 코드. 내용 판정 정책은 AI가 소유한다. 채팅 공유 검수도 같은 6개를 쓴다(KNK-2500).
        val RULE_CODES: Set<String> = setOf("EXPLICIT_SEXUAL_CONTENT", "DRUGS", "EXTREME_GORE",
            "SELF_HARM_PROMOTION", "HATE_VIOLENCE_INCITEMENT", "GAMBLING_PROMOTION")
        private val PERMANENT_IMAGE_CODES = setOf("IMAGE_INVALID", "IMAGE_UNREADABLE")

        private fun retryAllowed(hasIssues: Boolean, errorCode: String?, imageErrorCodes: Iterable<String?>): Boolean =
            !hasIssues && errorCode !in PERMANENT_IMAGE_CODES && imageErrorCodes.none { it in PERMANENT_IMAGE_CODES }

        fun invalidResponse(response: JsonNode): InvalidModerationResponse {
            val issues = response.path("issues")
            val imageErrors = response.path("image_errors")
            return InvalidModerationResponse(retryAllowed(issues.isArray && !issues.isEmpty,
                response.path("error_code").asString(),
                if (imageErrors.isArray) imageErrors.toList().map { it.path("error_code").asString() } else emptyList()))
        }
    }
}
class InvalidModerationResponse(val retryAllowed: Boolean) : IllegalArgumentException("Invalid moderation response")

fun interface StoryModerationClient { fun moderate(input: JsonNode): ModerationResult }

@Component
@ConditionalOnProperty(name = ["manyak.ai.moderation.stub"], havingValue = "true")
class StubStoryModerationClient : StoryModerationClient {
    override fun moderate(input: JsonNode) = ModerationResult("APPROVED", emptyList(), null)
}

@Component
@ConditionalOnProperty(name = ["manyak.ai.moderation.stub"], havingValue = "false", matchIfMissing = true)
class RestStoryModerationClient(
    @Value("\${manyak.ai.base-url}") baseUrl: String,
    @Value("\${manyak.ai.moderation.timeout:180s}") timeout: Duration,
    // 관측 레지스트리를 달아야 호출이 스팬이 되고 traceparent가 AI로 전파된다(KNK-1552). 테스트는 기본값(NOOP)으로 만든다.
    observationRegistry: ObservationRegistry = ObservationRegistry.NOOP,
    private val mapper: ObjectMapper = jacksonObjectMapper(),
) : StoryModerationClient {
    init { require(timeout > Duration.ofSeconds(150)) { "Moderation timeout must exceed 150 seconds" } }
    private val client = RestClient.builder().observationRegistry(observationRegistry).baseUrl(baseUrl)
        .requestFactory(JdkClientHttpRequestFactory(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()).apply { setReadTimeout(timeout) }).build()
    override fun moderate(input: JsonNode): ModerationResult {
        val response = client.post().uri("/api/v1/moderation/story")
            .headers { headers -> CorrelationHeaders.forwardingHeadersFromMdc().forEach { (name, value) -> headers.set(name, value) } }
            .body(input).retrieve().body(JsonNode::class.java) ?: error("Empty moderation response")
        val result = try {
            mapper.treeToValue(response, ModerationResult::class.java)
        } catch (_: JacksonException) {
            throw ModerationResult.invalidResponse(response)
        }
        return result.validated(input)
    }
}
