package com.knk.manyak.global.ratelimit

import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.feedback.repository.FeedbackRepository
import com.knk.manyak.global.observability.DeviceIdHasher
import com.knk.manyak.global.observability.StructuredLogger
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
import org.mockito.Mockito.mockingDetails
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.ObjectMapper
import java.util.UUID

/**
 * 게스트 요청 제한을 실제 필터 체인, 실제 Redis(임베디드)와 HTTP로 확인한다(CHAT 5-5, STORY 5-5, BACKEND 1-8).
 *
 * 단계와 공유 비밀은 컨텍스트를 새로 만들지 않도록 설정 빈을 테스트마다 바꾸고 되돌린다. 비밀은 시험용 가짜 값이다.
 * 대상 경로 가운데 채팅 경로는 없는 채팅 ID로 부른다. 상한은 본 처리 전에 판정하므로 본 처리의 결과(404 등)와 무관하게 센다.
 */
class GuestRequestLimitIntegrationTests : IntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var properties: GuestRequestLimitProperties
    @Autowired private lateinit var redis: StringRedisTemplate
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var jwt: JwtTokenProvider
    @Autowired private lateinit var tags: StoryCreationTagRepository
    @Autowired private lateinit var aiCalls: AiCallLogRepository
    @Autowired private lateinit var feedbacks: FeedbackRepository
    @Autowired private lateinit var deviceIdHasher: DeviceIdHasher
    @Autowired private lateinit var structuredLogger: StructuredLogger
    @Autowired private lateinit var meterRegistry: MeterRegistry
    @Autowired private lateinit var mapper: ObjectMapper

    private lateinit var original: Snapshot
    private var tagId: Long = 0

    @BeforeEach
    fun setUp() {
        cleaner.cleanAll()
        original = Snapshot.of(properties)
        properties.bffSharedSecret = SECRET
        tagId = tags.save(StoryCreationTag(category = SimpleStoryTagCategory.GENRE, name = "판타지", tagSource = StoryCreationTagSource.PREDEFINED)).id
    }

    @AfterEach
    fun restore() {
        original.applyTo(properties)
        cleaner.cleanAll()
    }

    @Test
    fun `막기 단계에서 같은 주소의 게스트 21번째 AI 요청은 429이고 본 처리를 하지 않는다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        val chatId = UUID.randomUUID()
        repeat(5) { assertThat(turnStream(chatId)).isNotEqualTo(429) }
        repeat(5) { assertThat(regenerate(chatId)).isNotEqualTo(429) }
        repeat(5) { assertThat(choices(chatId)).isNotEqualTo(429) }
        repeat(5) { assertThat(storylines(device = "limit-${UUID.randomUUID()}").status).isEqualTo(201) }
        val aiCallsBefore = aiCalls.count()
        val device = "limit-${UUID.randomUUID()}"

        val rejected = storylines(device = device)

        assertThat(rejected.status).isEqualTo(429)
        assertThat(rejected.retryAfter!!.toLong()).isBetween(1L, 60L)
        val body = mapper.readTree(rejected.body)
        assertThat(body["status"].asInt()).isEqualTo(429)
        assertThat(body["code"].asText()).isEqualTo("TOO_MANY_REQUESTS")
        assertThat(body["message"].asText()).isEqualTo("요청이 너무 많습니다. 잠시 후 다시 시도해 주세요.")
        assertThat(body["path"].asText()).isEqualTo("/api/v1/stories/simple/storylines")
        assertThat(body["details"].size()).isZero()
        assertThat(aiCalls.count()).isEqualTo(aiCallsBefore)
        assertThat(redis.hasKey("guest_trial:${deviceIdHasher.hash(device)}:storyline_generation")).isFalse()
    }

    @Test
    fun `게스트가 한도에 걸린 뒤에도 같은 주소의 회원은 계속 성공하고 세지 않는다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        properties.a3.mode = RequestLimitMode.BLOCK
        repeat(20) { storylines(device = "limit-${UUID.randomUUID()}") }
        assertThat(storylines(device = "limit-${UUID.randomUUID()}").status).isEqualTo(429)
        repeat(5) { assertThat(feedback().status).isEqualTo(201) }
        assertThat(feedback().status).isEqualTo(429)
        val countersBefore = limitCounters()
        val member = users.save(User(nickname = "limit-member"))
        val token = jwt.issueAccessToken(member.publicId)

        repeat(25) { assertThat(storylines(device = "member-${UUID.randomUUID()}", token = token).status).isEqualTo(201) }
        repeat(3) { assertThat(choices(UUID.randomUUID(), token = token)).isNotEqualTo(429) }
        repeat(7) { assertThat(feedback(token = token).status).isEqualTo(201) }

        assertThat(limitCounters()).isEqualTo(countersBefore)
        assertThat(feedbacks.findAll().count { it.userId == member.id }).isEqualTo(7)
    }

    @Test
    fun `게스트 허용 경로의 무효 토큰은 상한보다 먼저 401로 끝나고 세지 않는다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        val chatId = UUID.randomUUID()

        repeat(25) { assertThat(choices(chatId, token = "not-a-jwt")).isEqualTo(401) }
        assertThat(limitCounters()).isEmpty()

        repeat(20) { choices(chatId) }
        assertThat(choices(chatId)).isEqualTo(429)
        val countersBefore = limitCounters()

        // 같은 주소의 게스트가 한도에 걸린 뒤에도 무효 토큰은 429가 아니라 인증 판정의 401이다(BACKEND 1-8 서버 판정 순서).
        assertThat(choices(chatId, token = "not-a-jwt")).isEqualTo(401)
        assertThat(storylines(device = "forged-${UUID.randomUUID()}", token = "not-a-jwt").status).isEqualTo(401)
        assertThat(limitCounters()).isEqualTo(countersBefore)
    }

    @Test
    fun `관측 단계의 21번째 요청은 정상 처리하고 주소 해시만 담긴 경고와 지표를 남긴다`() {
        properties.a1.mode = RequestLimitMode.OBSERVE
        val observedBefore = decisions("A1", "observe", "observed")
        repeat(20) { storylines(device = "observe-${UUID.randomUUID()}") }

        val response = storylines(device = "observe-${UUID.randomUUID()}")

        assertThat(response.status).isEqualTo(201)
        assertThat(decisions("A1", "observe", "observed") - observedBefore).isEqualTo(1.0)
        val fields = exceededWarnings().single()
        assertThat(fields).containsEntry("limit_id", "A1").containsEntry("mode", "observe")
            .containsEntry("route", "/api/v1/stories/simple/storylines").containsEntry("requester_source", "connection")
        assertThat(fields["requester_hash"] as String).startsWith(RequesterAddressHasher.PREFIX)
        assertThat(fields.values.joinToString()).doesNotContain("127.0.0.1").doesNotContain("0:0:0:0:0:0:0:1")
    }

    @Test
    fun `앱 컨텍스트가 뜨면 요청 제한 지표 계열이 모두 등록돼 있다`() {
        // 같은 컨텍스트의 다른 시험이 값을 올렸을 수 있어 계열의 존재만 본다. 0에서 시작하는지는 GuestRequestLimitMetersTests가 본다.
        assertThat(GuestRequestLimitMetersTests.decisionSeries(meterRegistry))
            .containsAll(GuestRequestLimitMetersTests.EXPECTED_DECISIONS)
            .contains("A2/observe/observed", "A2/block/blocked", "A4/observe/observed", "A4/block/blocked")
            .doesNotContain("A4/observe/store_error", "A4/block/store_error")
        assertThat(GuestRequestLimitMetersTests.unknownBffSeries(meterRegistry)).contains("missing", "invalid")
    }

    @Test
    fun `끔 단계는 세지 않는다`() {
        repeat(22) { assertThat(storylines(device = "off-${UUID.randomUUID()}").status).isEqualTo(201) }

        assertThat(limitCounters()).isEmpty()
    }

    @Test
    fun `공유 비밀이 맞으면 BFF가 실은 주소별로 따로 센다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        val chatId = UUID.randomUUID()

        repeat(20) {
            assertThat(choices(chatId, bff = SECRET, clientIp = "198.51.100.10")).isNotEqualTo(429)
            assertThat(choices(chatId, bff = SECRET, clientIp = "198.51.100.11")).isNotEqualTo(429)
        }

        assertThat(choices(chatId, bff = SECRET, clientIp = "198.51.100.10")).isEqualTo(429)
        assertThat(choices(chatId, bff = SECRET, clientIp = "198.51.100.12")).isNotEqualTo(429)
    }

    @Test
    fun `공유 비밀이 틀리면 주소 헤더를 무시하고 연결 주소로 센다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        val chatId = UUID.randomUUID()

        val statuses = (1..21).map { choices(chatId, bff = "forged-secret", clientIp = "198.51.100.${it + 20}") }

        assertThat(statuses.take(20)).doesNotContain(429)
        assertThat(statuses.last()).isEqualTo(429)
    }

    @Test
    fun `공유 비밀 없이 보낸 주소 헤더도 무시한다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        val chatId = UUID.randomUUID()

        val statuses = (1..21).map { choices(chatId, clientIp = "198.51.100.${it + 50}") }

        assertThat(statuses.last()).isEqualTo(429)
    }

    @Test
    fun `주소가 없거나 형식이 틀린 BFF 요청은 하나의 묶음으로 세고 요청마다 기록한다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        val unknownBefore = meterRegistry.find(GuestRequestLimitMeters.UNKNOWN_BFF).counters().sumOf { it.count() }

        val missing = (1..11).map { choices(UUID.randomUUID(), bff = SECRET) }
        val invalid = (1..10).map { choices(UUID.randomUUID(), bff = SECRET, clientIp = "not-an-ip-$it") }

        assertThat(missing + invalid.dropLast(1)).doesNotContain(429)
        assertThat(invalid.last()).isEqualTo(429)
        val unknownAfter = meterRegistry.find(GuestRequestLimitMeters.UNKNOWN_BFF).counters().sumOf { it.count() }
        assertThat(unknownAfter - unknownBefore).isEqualTo(21.0)
        assertThat(redis.keys("request_limit:A1:*")).containsExactly("request_limit:A1:${RequesterAddress.UNKNOWN_BFF_KEY}")
    }

    @Test
    fun `IPv6 주소는 64비트 대역 하나로 센다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        val chatId = UUID.randomUUID()

        repeat(20) { assertThat(choices(chatId, bff = SECRET, clientIp = "2001:db8:7:8::${it + 1}")).isNotEqualTo(429) }

        assertThat(choices(chatId, bff = SECRET, clientIp = "2001:db8:7:8:ffff::1")).isEqualTo(429)
        assertThat(choices(chatId, bff = SECRET, clientIp = "2001:db8:7:9::1")).isNotEqualTo(429)
    }

    @Test
    fun `막기 단계에서 같은 주소의 게스트 6번째 피드백은 429이고 저장하지 않는다`() {
        properties.a3.mode = RequestLimitMode.BLOCK

        repeat(5) { assertThat(feedback().status).isEqualTo(201) }
        val rejected = feedback()

        assertThat(rejected.status).isEqualTo(429)
        assertThat(rejected.retryAfter!!.toLong()).isBetween(3_540L, 3_600L)
        assertThat(mapper.readTree(rejected.body)["code"].asText()).isEqualTo("TOO_MANY_REQUESTS")
        assertThat(feedbacks.count()).isEqualTo(5)
    }

    @Test
    fun `만료되거나 위조된 토큰의 피드백은 게스트로 센다`() {
        properties.a3.mode = RequestLimitMode.BLOCK

        repeat(5) { feedback(token = "not-a-jwt") }

        assertThat(feedback(token = "not-a-jwt").status).isEqualTo(429)
    }

    private data class Response(val status: Int, val retryAfter: String?, val body: String?)

    private fun RestTestClient.RequestHeadersSpec<*>.headers(token: String?, bff: String?, clientIp: String?) = apply {
        token?.let { header("Authorization", "Bearer $it") }
        bff?.let { header(RequesterAddressResolver.BFF_SECRET_HEADER, it) }
        clientIp?.let { header(RequesterAddressResolver.CLIENT_IP_HEADER, it) }
    }

    private fun exchange(spec: RestTestClient.RequestHeadersSpec<*>): Response {
        val result = spec.exchange().expectBody(String::class.java).returnResult()
        return Response(result.status.value(), result.responseHeaders.getFirst("Retry-After"), result.responseBody)
    }

    private fun storylines(device: String, token: String? = null, bff: String? = null, clientIp: String? = null): Response = exchange(
        client.post().uri("/api/v1/stories/simple/storylines")
            .header("X-Manyak-Device-Id", device)
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("requestId" to UUID.randomUUID(), "genreTagIds" to listOf(tagId), "protagonist" to emptyMap<String, String>()))
            .headers(token, bff, clientIp),
    )

    private fun turnStream(chatId: UUID): Int = exchange(
        client.post().uri("/api/v1/chats/$chatId/turns/stream").header("X-Manyak-Device-Id", "limit-chat")
            .contentType(MediaType.APPLICATION_JSON).body("""{"input":"안녕"}"""),
    ).status

    private fun regenerate(chatId: UUID): Int = exchange(
        client.post().uri("/api/v1/chats/$chatId/turns/regenerate/stream").header("X-Manyak-Device-Id", "limit-chat")
            .contentType(MediaType.APPLICATION_JSON).body("{}"),
    ).status

    private fun choices(chatId: UUID, token: String? = null, bff: String? = null, clientIp: String? = null): Int = exchange(
        client.post().uri("/api/v1/chats/$chatId/turns/1/choices").header("X-Manyak-Device-Id", "limit-chat")
            .contentType(MediaType.APPLICATION_JSON).body("{}")
            .headers(token, bff, clientIp),
    ).status

    private fun feedback(token: String? = null): Response = exchange(
        client.post().uri("/api/v1/feedbacks").contentType(MediaType.APPLICATION_JSON)
            .body("""{"body":"요청 제한 시험 피드백"}""")
            .headers(token, null, null),
    )

    private fun limitCounters(): Map<String, String?> =
        redis.keys("request_limit:*").orEmpty().associateWith { redis.opsForValue().get(it) }

    private fun decisions(limit: String, mode: String, result: String): Double =
        meterRegistry.find(GuestRequestLimitMeters.DECISIONS).tags("limit", limit, "mode", mode, "result", result).counter()?.count() ?: 0.0

    @Suppress("UNCHECKED_CAST")
    private fun exceededWarnings(): List<Map<String, Any?>> =
        mockingDetails(structuredLogger).invocations
            .filter { it.method.name == "warn" && it.arguments.size == 2 && it.arguments[0] == GuestRequestLimiter.EVENT_EXCEEDED }
            .map { it.arguments[1] as Map<String, Any?> }

    /** 테스트가 바꾸는 설정값의 원래 값. */
    private data class Snapshot(
        val secret: String,
        val a1: Triple<RequestLimitMode, Long, Long?>,
        val a3: Triple<RequestLimitMode, Long, Long?>,
    ) {
        fun applyTo(properties: GuestRequestLimitProperties) {
            properties.bffSharedSecret = secret
            properties.a1.apply { mode = a1.first; maxRequests = a1.second; unknownBffMaxRequests = a1.third }
            properties.a3.apply { mode = a3.first; maxRequests = a3.second; unknownBffMaxRequests = a3.third }
        }

        companion object {
            fun of(properties: GuestRequestLimitProperties) = Snapshot(
                properties.bffSharedSecret,
                Triple(properties.a1.mode, properties.a1.maxRequests, properties.a1.unknownBffMaxRequests),
                Triple(properties.a3.mode, properties.a3.maxRequests, properties.a3.unknownBffMaxRequests),
            )
        }
    }

    private companion object {
        const val SECRET = "test-only-bff-secret"
    }
}
