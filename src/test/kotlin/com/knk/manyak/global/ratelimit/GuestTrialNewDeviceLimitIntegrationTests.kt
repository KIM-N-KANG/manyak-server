package com.knk.manyak.global.ratelimit

import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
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
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A2 새 기기 상한을 실제 체험 예약, 실제 Redis(임베디드)와 HTTP로 확인한다(PAYMENT 5-5, BACKEND 1-8).
 *
 * 게스트 체험 예약은 간편 제작 스토리라인 생성으로 일으킨다(기기마다 스토리라인 체험 카운터를 예약한다). 테스트 요청은 모두 같은
 * 연결 주소(127.0.0.1)에서 오므로 한 주소의 새 기기를 센다. 단계는 컨텍스트를 새로 만들지 않도록 설정 빈을 바꾸고 되돌린다.
 */
class GuestTrialNewDeviceLimitIntegrationTests : IntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var properties: GuestRequestLimitProperties
    @Autowired private lateinit var redis: StringRedisTemplate
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var jwt: JwtTokenProvider
    @Autowired private lateinit var tags: StoryCreationTagRepository
    @Autowired private lateinit var aiCalls: AiCallLogRepository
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
        properties.a2.mode = RequestLimitMode.BLOCK
        tagId = tags.save(StoryCreationTag(category = SimpleStoryTagCategory.GENRE, name = "판타지", tagSource = StoryCreationTagSource.PREDEFINED)).id
    }

    @AfterEach
    fun restore() {
        original.applyTo(properties)
        cleaner.cleanAll()
    }

    @Test
    fun `막기 단계에서 같은 주소의 새 기기는 10대까지 예약하고 11번째는 예약 없이 402다`() {
        val devices = (1..11).map { "a2-${UUID.randomUUID()}" }
        val blockedBefore = decisions("block", "blocked")

        val statuses = devices.take(10).map { storylines(it).status }
        val aiCallsBefore = aiCalls.count()
        val rejected = storylines(devices.last())

        assertThat(statuses).containsOnly(201)
        assertThat(rejected.status).isEqualTo(402)
        val body = mapper.readTree(rejected.body)
        assertThat(body["code"].asText()).isEqualTo("GUEST_TRIAL_LIMIT_EXCEEDED")
        assertThat(body["message"].asText()).isEqualTo("게스트 체험 한도를 모두 사용했습니다.")
        assertThat(aiCalls.count()).isEqualTo(aiCallsBefore)
        assertThat(trialKeys(devices.last())).isEmpty()
        assertThat(newDevices()).isEqualTo(10)
        assertThat(decisions("block", "blocked") - blockedBefore).isEqualTo(1.0)
        val fields = exceededWarnings().single()
        assertThat(fields).containsEntry("limit_id", "A2").containsEntry("mode", "block")
            .containsEntry("route", "/api/v1/stories/simple/storylines").containsEntry("count", 11L)
        assertThat(fields.values.joinToString()).doesNotContain("127.0.0.1").doesNotContain("0:0:0:0:0:0:0:1")
    }

    @Test
    fun `한도 직전과 도달은 예약하고 다시 와도 막힌 기기는 계속 402이고 더 세지 않는다`() {
        properties.a2.maxRequests = 3
        assertThat(storylines("a2-1").status).isEqualTo(201)
        assertThat(storylines("a2-2").status).isEqualTo(201)

        assertThat(storylines("a2-3").status).isEqualTo(201)
        repeat(3) { assertThat(storylines("a2-4").status).isEqualTo(402) }

        assertThat(newDevices()).isEqualTo(3)
        assertThat(exceededWarnings()).hasSize(3).allSatisfy { assertThat(it).containsEntry("count", 4L) }
    }

    @Test
    fun `상한 뒤에도 이미 예약한 기기와 같은 주소의 회원은 기기와 계정 카운터로만 판정한다`() {
        val devices = (1..10).map { "a2-${UUID.randomUUID()}" }
        devices.forEach { assertThat(storylines(it).status).isEqualTo(201) }
        assertThat(storylines("a2-${UUID.randomUUID()}").status).isEqualTo(402)
        val member = users.save(User(nickname = "a2-member"))
        val token = jwt.issueAccessToken(member.publicId)

        repeat(4) { assertThat(storylines(devices.first()).status).isEqualTo(201) }
        assertThat(storylines(devices.first()).status).isEqualTo(402)
        repeat(12) { assertThat(storylines("member-${UUID.randomUUID()}", token = token).status).isEqualTo(201) }

        assertThat(newDevices()).isEqualTo(10)
        assertThat(redis.opsForValue().get("guest_trial:${deviceIdHasher.hash(devices.first())}:storyline_generation")).isEqualTo("5")
        assertThat(exceededWarnings()).hasSize(1)
    }

    @Test
    fun `창은 주소의 첫 새 기기부터 24시간이고 끝나면 새 기기를 다시 예약한다`() {
        (1..10).forEach { assertThat(storylines("a2-$it").status).isEqualTo(201) }
        assertThat(storylines("a2-11").status).isEqualTo(402)
        val key = redis.keys("request_limit:A2:*").single()
        assertThat(redis.getExpire(key, TimeUnit.SECONDS)).isBetween(Duration.ofHours(24).seconds - 60, Duration.ofHours(24).seconds)

        redis.expire(key, Duration.ofMillis(1))
        Thread.sleep(20)

        assertThat(storylines("a2-11").status).isEqualTo(201)
        assertThat(newDevices()).isEqualTo(1)
    }

    @Test
    fun `관측 단계의 11번째 새 기기는 예약하고 초과 판정을 기록한다`() {
        properties.a2.mode = RequestLimitMode.OBSERVE
        val observedBefore = decisions("observe", "observed")

        val statuses = (1..11).map { storylines("a2-${UUID.randomUUID()}").status }

        assertThat(statuses).containsOnly(201)
        assertThat(decisions("observe", "observed") - observedBefore).isEqualTo(1.0)
        assertThat(exceededWarnings().single()).containsEntry("limit_id", "A2").containsEntry("mode", "observe")
    }

    @Test
    fun `끔 단계는 세지 않는다`() {
        properties.a2.mode = RequestLimitMode.OFF

        repeat(12) { assertThat(storylines("a2-${UUID.randomUUID()}").status).isEqualTo(201) }

        assertThat(redis.keys("request_limit:A2:*")).isEmpty()
    }

    @Test
    fun `BFF가 실은 주소별로 따로 센다`() {
        (1..10).forEach { assertThat(storylines("x-$it", clientIp = "198.51.100.10").status).isEqualTo(201) }
        assertThat(storylines("x-11", clientIp = "198.51.100.10").status).isEqualTo(402)

        assertThat(storylines("y-1", clientIp = "198.51.100.11").status).isEqualTo(201)
    }

    @Test
    fun `같은 새 기기의 동시 첫 요청은 한 번만 센다`() {
        (1..9).forEach { assertThat(storylines("a2-$it").status).isEqualTo(201) }
        val device = "a2-concurrent"
        val pool = Executors.newFixedThreadPool(6)
        val start = CountDownLatch(1)
        try {
            val results = (1..6).map {
                pool.submit<Int> {
                    start.await()
                    storylines(device).status
                }
            }
            start.countDown()
            val statuses = results.map { it.get(60, TimeUnit.SECONDS) }

            // 기기의 스토리라인 체험은 5회라 하나는 기기 한도로 402다. 새 기기 상한으로 막힌 요청은 없다.
            assertThat(statuses.count { it == 201 }).isEqualTo(5)
            assertThat(newDevices()).isEqualTo(10)
            assertThat(exceededWarnings()).isEmpty()
        } finally {
            pool.shutdownNow()
        }
        assertThat(storylines("a2-11").status).isEqualTo(402)
    }

    private data class Response(val status: Int, val body: String?)

    private fun storylines(device: String, token: String? = null, clientIp: String? = null): Response {
        val spec = client.post().uri("/api/v1/stories/simple/storylines")
            .header("X-Manyak-Device-Id", device)
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("requestId" to UUID.randomUUID(), "genreTagIds" to listOf(tagId), "protagonist" to emptyMap<String, String>()))
        token?.let { spec.header("Authorization", "Bearer $it") }
        clientIp?.let {
            spec.header(RequesterAddressResolver.BFF_SECRET_HEADER, SECRET)
            spec.header(RequesterAddressResolver.CLIENT_IP_HEADER, it)
        }
        val result = spec.exchange().expectBody(String::class.java).returnResult()
        return Response(result.status.value(), result.responseBody)
    }

    private fun trialKeys(device: String): Set<String> = redis.keys("guest_trial:${deviceIdHasher.hash(device)}:*").orEmpty()

    /** 주소 하나의 새 기기 수. 테스트 요청은 모두 같은 주소에서 오므로 A2 키는 하나다. */
    private fun newDevices(): Long = redis.keys("request_limit:A2:*").orEmpty().sumOf { redis.opsForHash<String, String>().size(it) }

    private fun decisions(mode: String, result: String): Double =
        meterRegistry.find(GuestRequestLimitMeters.DECISIONS).tags("limit", "A2", "mode", mode, "result", result).counter()?.count() ?: 0.0

    @Suppress("UNCHECKED_CAST")
    private fun exceededWarnings(): List<Map<String, Any?>> =
        mockingDetails(structuredLogger).invocations
            .filter { it.method.name == "warn" && it.arguments.size == 2 && it.arguments[0] == GuestRequestLimiter.EVENT_EXCEEDED }
            .map { it.arguments[1] as Map<String, Any?> }
            .filter { it["limit_id"] == "A2" }

    private data class Snapshot(val secret: String, val mode: RequestLimitMode, val max: Long, val unknownBff: Long?) {
        fun applyTo(properties: GuestRequestLimitProperties) {
            properties.bffSharedSecret = secret
            properties.a2.apply { mode = this@Snapshot.mode; maxRequests = max; unknownBffMaxRequests = unknownBff }
        }

        companion object {
            fun of(properties: GuestRequestLimitProperties) =
                Snapshot(properties.bffSharedSecret, properties.a2.mode, properties.a2.maxRequests, properties.a2.unknownBffMaxRequests)
        }
    }

    private companion object {
        const val SECRET = "test-only-bff-secret"
    }
}
