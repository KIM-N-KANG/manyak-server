package com.knk.manyak.global.ratelimit

import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.global.observability.DeviceIdHasher
import com.knk.manyak.global.observability.aicall.AiCallLogRepository
import com.knk.manyak.story.dto.SimpleStoryTagCategory
import com.knk.manyak.story.dto.StoryCreationTagSource
import com.knk.manyak.story.entity.StoryCreationTag
import com.knk.manyak.story.repository.StoryCreationTagRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.data.redis.core.StringRedisTemplate
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID

/**
 * A4 게스트 본문 상한을 실제 Tomcat과 필터 체인으로 확인한다(CHAT 5-5, BACKEND 1-8).
 *
 * 길이 헤더가 있는 요청과 길이 헤더 없는 청크 전송을 JDK HTTP 클라이언트로 보낸다. 본문은 유효한 JSON 뒤를 공백으로 채워 크기를 맞춘다.
 */
class GuestBodyLimitIntegrationTests : IntegrationTest() {
    @LocalServerPort private var port = 0
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var properties: GuestRequestLimitProperties
    @Autowired private lateinit var redis: StringRedisTemplate
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var jwt: JwtTokenProvider
    @Autowired private lateinit var tags: StoryCreationTagRepository
    @Autowired private lateinit var aiCalls: AiCallLogRepository
    @Autowired private lateinit var deviceIdHasher: DeviceIdHasher
    @Autowired private lateinit var meterRegistry: MeterRegistry
    @Autowired private lateinit var mapper: ObjectMapper

    private lateinit var originalA1: RequestLimitMode
    private lateinit var originalA4: RequestLimitMode
    private var tagId: Long = 0

    @BeforeEach
    fun setUp() {
        cleaner.cleanAll()
        originalA1 = properties.a1.mode
        originalA4 = properties.a4.mode
        properties.a1.mode = RequestLimitMode.BLOCK
        properties.a4.mode = RequestLimitMode.BLOCK
        tagId = tags.save(StoryCreationTag(category = SimpleStoryTagCategory.GENRE, name = "판타지", tagSource = StoryCreationTagSource.PREDEFINED)).id
    }

    @AfterEach
    fun restore() {
        properties.a1.mode = originalA1
        properties.a4.mode = originalA4
        cleaner.cleanAll()
    }

    @Test
    fun `게스트 본문이 정확히 64 KiB면 처리하고 1바이트 넘으면 413이며 본 처리와 A1에 닿지 않는다`() {
        val exact = post("/api/v1/stories/simple/storylines", storylineBody(LIMIT), device = "a4-exact")
        val aiCallsBefore = aiCalls.count()
        val a1Before = redis.opsForValue().get(a1Key())

        val over = post("/api/v1/stories/simple/storylines", storylineBody(LIMIT + 1), device = "a4-over")

        assertThat(exact.status).isEqualTo(201)
        assertThat(over.status).isEqualTo(413)
        val body = mapper.readTree(over.body)
        assertThat(body["status"].asInt()).isEqualTo(413)
        assertThat(body["code"].asText()).isEqualTo("PAYLOAD_TOO_LARGE")
        assertThat(body["message"].asText()).isEqualTo("요청 본문이 너무 큽니다.")
        assertThat(body["path"].asText()).isEqualTo("/api/v1/stories/simple/storylines")
        assertThat(body["details"].size()).isZero()
        assertThat(aiCalls.count()).isEqualTo(aiCallsBefore)
        assertThat(redis.keys("guest_trial:${deviceIdHasher.hash("a4-over")}:*")).isEmpty()
        assertThat(redis.opsForValue().get(a1Key())).isEqualTo(a1Before)
    }

    @Test
    fun `길이 헤더 없는 청크 본문도 64 KiB까지 처리하고 넘으면 413이다`() {
        val exact = post("/api/v1/stories/simple/storylines", storylineBody(LIMIT), device = "a4-chunk-exact", chunked = true)
        val over = post("/api/v1/stories/simple/storylines", storylineBody(LIMIT + 1), device = "a4-chunk-over", chunked = true)
        val huge = post("/api/v1/stories/simple/storylines", storylineBody(4 * 1024 * 1024), device = "a4-chunk-huge", chunked = true)

        assertThat(exact.status).isEqualTo(201)
        assertThat(over.status).isEqualTo(413)
        assertThat(mapper.readTree(over.body)["code"].asText()).isEqualTo("PAYLOAD_TOO_LARGE")
        assertThat(huge.status).isEqualTo(413)
    }

    @Test
    fun `게스트 이어쓰기의 64 KiB 초과 본문은 길이 헤더가 있든 없든 413이다`() {
        val path = "/api/v1/chats/${UUID.randomUUID()}/turns/stream"

        assertThat(post(path, turnBody(LIMIT + 1), device = "a4-chat").status).isEqualTo(413)
        assertThat(post(path, turnBody(LIMIT + 1), device = "a4-chat", chunked = true).status).isEqualTo(413)
    }

    @Test
    fun `회원 요청은 본문 상한을 받지 않고 기존 입력 검증으로 판정한다`() {
        val member = users.save(User(nickname = "a4-member"))
        val token = jwt.issueAccessToken(member.publicId)

        val turn = post("/api/v1/chats/${UUID.randomUUID()}/turns/stream", turnBody(LIMIT + 1024, input = "가".repeat(3_001)), token = token)
        val storylines = post("/api/v1/stories/simple/storylines", storylineBody(LIMIT + 1024), token = token, chunked = true)

        assertThat(turn.status).isEqualTo(400)
        assertThat(storylines.status).isEqualTo(201)
    }

    @Test
    fun `관측 단계의 초과는 처리하고 초과 판정을 기록한다`() {
        properties.a4.mode = RequestLimitMode.OBSERVE
        val observedBefore = decisions("observe", "observed")

        val response = post("/api/v1/stories/simple/storylines", storylineBody(LIMIT + 1), device = "a4-observe", chunked = true)

        assertThat(response.status).isEqualTo(201)
        assertThat(decisions("observe", "observed") - observedBefore).isEqualTo(1.0)
    }

    @Test
    fun `대상 밖 경로는 본문 상한을 받지 않는다`() {
        // 공개 인증 경로(로그인)는 인증 수준이 선택이나 게스트 허용이 아니다.
        val response = post("/api/v1/auth/login/google", " ".repeat(LIMIT + 1))

        assertThat(response.status).isNotEqualTo(413)
    }

    private data class Response(val status: Int, val body: String)

    private fun post(path: String, body: String, device: String? = null, token: String? = null, chunked: Boolean = false): Response {
        val bytes = body.toByteArray()
        val request = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
            .header("Content-Type", "application/json")
            .apply {
                device?.let { header("X-Manyak-Device-Id", it) }
                token?.let { header("Authorization", "Bearer $it") }
            }
            .POST(if (chunked) HttpRequest.BodyPublishers.ofInputStream { bytes.inputStream() } else HttpRequest.BodyPublishers.ofByteArray(bytes))
            .build()
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().use {
            val response = it.send(request, HttpResponse.BodyHandlers.ofString())
            Response(response.statusCode(), response.body())
        }
    }

    private fun storylineBody(size: Int): String =
        pad("""{"requestId":"${UUID.randomUUID()}","genreTagIds":[$tagId],"protagonist":{}}""", size)

    private fun turnBody(size: Int, input: String = "안녕"): String = pad("""{"input":"$input"}""", size)

    private fun pad(json: String, size: Int): String {
        val length = json.toByteArray().size
        require(length <= size) { "본문이 이미 $size 바이트를 넘는다" }
        return json + " ".repeat(size - length)
    }

    private fun a1Key(): String = redis.keys("request_limit:A1:*").orEmpty().singleOrNull() ?: "request_limit:A1:none"

    private fun decisions(mode: String, result: String): Double =
        meterRegistry.find(GuestRequestLimitMeters.DECISIONS).tags("limit", "A4", "mode", mode, "result", result).counter()?.count() ?: 0.0

    private companion object {
        const val LIMIT = 64 * 1024
    }
}
