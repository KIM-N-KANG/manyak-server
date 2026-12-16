package com.knk.manyak.global.ratelimit

import com.knk.manyak.global.observability.StructuredLogger
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.servlet.HandlerMapping
import java.net.ServerSocket
import java.time.Duration

/**
 * A2 판정 규칙(BACKEND 1-8, PAYMENT 5-1-6). 저장소는 가짜를 쓰고 저장소 장애만 닫힌 포트의 실제 Redis 저장소로 본다.
 * 실제 체험 예약과 HTTP는 [GuestTrialNewDeviceLimitIntegrationTests]가 본다.
 */
class NewDeviceTrialLimitTests {

    private val properties = GuestRequestLimitProperties().apply { bffSharedSecret = SECRET }
    private val store = DistinctFakeStore()
    private val logger = RecordingLogger()
    private val meters = SimpleMeterRegistry()
    private var member = false
    private var newDeviceChecks = 0

    private fun limiter(store: RequestLimitStore = this.store) = GuestRequestLimiter(
        properties = properties,
        resolver = RequesterAddressResolver(properties),
        store = store,
        hasher = RequesterAddressHasher("test-pepper"),
        logger = logger,
        meterRegistry = meters,
        guestPolicy = { !member },
    )

    private fun inRequest(remote: String = "203.0.113.7", secret: String? = null, clientIp: String? = null) {
        val request = MockHttpServletRequest("POST", "/api/v1/stories/simple/storylines").apply {
            remoteAddr = remote
            setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/v1/stories/simple/storylines")
            secret?.let { addHeader(RequesterAddressResolver.BFF_SECRET_HEADER, it) }
            clientIp?.let { addHeader(RequesterAddressResolver.CLIENT_IP_HEADER, it) }
        }
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))
    }

    private fun GuestRequestLimiter.admitNew(device: String, isNew: Boolean = true) = admit(device, emptyList()) {
        newDeviceChecks++
        isNew
    }.allowed

    private fun count(mode: String, result: String): Double =
        meters.find(GuestRequestLimitMeters.DECISIONS).tags("limit", "A2", "mode", mode, "result", result).counter()?.count() ?: 0.0

    @AfterEach
    fun tearDown() {
        RequestContextHolder.resetRequestAttributes()
    }

    @Test
    fun `끔 단계면 새 기기인지 보지도 않고 세지 않는다`() {
        inRequest()
        val limiter = limiter()

        repeat(12) { assertThat(limiter.admitNew("device-$it")).isTrue() }

        assertThat(newDeviceChecks).isZero()
        assertThat(store.hits).isZero()
    }

    @Test
    fun `막기 단계에서 같은 주소의 새 기기 9번째와 10번째는 예약하고 11번째는 막는다`() {
        properties.a2.mode = RequestLimitMode.BLOCK
        inRequest()
        val limiter = limiter()

        val results = (1..11).map { limiter.admitNew("device-$it") }

        assertThat(results.take(10)).containsOnly(true)
        assertThat(results.last()).isFalse()
        assertThat(count("block", "allowed")).isEqualTo(10.0)
        assertThat(count("block", "blocked")).isEqualTo(1.0)
        val (event, fields) = logger.warnings.single()
        assertThat(event).isEqualTo(GuestRequestLimiter.EVENT_EXCEEDED)
        assertThat(fields).containsEntry("limit_id", "A2").containsEntry("mode", "block")
            .containsEntry("route", "/api/v1/stories/simple/storylines").containsEntry("count", 11L).containsEntry("limit", 10L)
        assertThat(fields["requester_hash"] as String).startsWith(RequesterAddressHasher.PREFIX)
        assertThat(fields.values.joinToString()).doesNotContain("203.0.113.7")
        assertThat(store.windows).containsOnly(Duration.ofHours(24))
    }

    @Test
    fun `이미 센 기기는 다시 와도 같은 판정이고 더 세지 않는다`() {
        properties.a2.mode = RequestLimitMode.BLOCK
        inRequest()
        val limiter = limiter()
        (1..11).forEach { limiter.admitNew("device-$it") }

        assertThat(limiter.admitNew("device-3")).isTrue()
        assertThat(limiter.admitNew("device-11")).isFalse()
        assertThat(store.members.values.single()).hasSize(10)
    }

    @Test
    fun `이미 체험을 시작한 기기와 회원 요청은 세지 않는다`() {
        properties.a2.mode = RequestLimitMode.BLOCK
        inRequest()
        val limiter = limiter()
        (1..11).forEach { limiter.admitNew("device-$it") }
        val hitsBefore = store.hits

        assertThat(limiter.admitNew("started-device", isNew = false)).isTrue()
        member = true
        val checksBefore = newDeviceChecks
        repeat(5) { assertThat(limiter.admitNew("member-device-$it")).isTrue() }

        assertThat(store.hits).isEqualTo(hitsBefore)
        assertThat(newDeviceChecks).isEqualTo(checksBefore)
    }

    @Test
    fun `관측 단계의 11번째 새 기기는 예약하고 초과만 기록한다`() {
        properties.a2.mode = RequestLimitMode.OBSERVE
        inRequest()
        val limiter = limiter()

        val results = (1..11).map { limiter.admitNew("device-$it") }

        assertThat(results).containsOnly(true)
        assertThat(count("observe", "observed")).isEqualTo(1.0)
        assertThat(logger.warnings.single().second).containsEntry("limit_id", "A2").containsEntry("mode", "observe")
    }

    @Test
    fun `주소가 다르면 따로 센다`() {
        properties.a2.mode = RequestLimitMode.BLOCK
        val limiter = limiter()
        inRequest(secret = SECRET, clientIp = "198.51.100.10")
        (1..10).forEach { assertThat(limiter.admitNew("a-$it")).isTrue() }
        assertThat(limiter.admitNew("a-11")).isFalse()

        inRequest(secret = SECRET, clientIp = "198.51.100.11")

        assertThat(limiter.admitNew("b-1")).isTrue()
    }

    @Test
    fun `주소 불명 BFF 묶음은 별도 횟수를 쓴다`() {
        properties.a2.mode = RequestLimitMode.BLOCK
        properties.a2.unknownBffMaxRequests = 2
        inRequest(secret = SECRET)
        val limiter = limiter()

        assertThat((1..3).map { limiter.admitNew("device-$it") }).containsExactly(true, true, false)
    }

    @Test
    fun `요청 밖에서 부르면 세지 않고 남긴다`() {
        properties.a2.mode = RequestLimitMode.BLOCK
        val limiter = limiter()

        assertThat(limiter.admitNew("device-1")).isTrue()

        assertThat(store.hits).isZero()
        assertThat(logger.warnings.single().first).isEqualTo(GuestRequestLimiter.EVENT_NO_REQUEST)
    }

    @Test
    fun `상한 저장소에 닿지 못하면 예약을 막지 않고 경고와 지표를 남긴다`() {
        properties.a2.mode = RequestLimitMode.BLOCK
        inRequest()
        val deadPort = ServerSocket(0).use { it.localPort }
        val deadStore = RedisRequestLimitStore(RedisStandaloneConfiguration("127.0.0.1", deadPort), false, properties.storeTimeout)
        try {
            assertThat(limiter(deadStore).admitNew("device-1")).isTrue()

            assertThat(count("block", "store_error")).isEqualTo(1.0)
            assertThat(logger.warnings.single().first).isEqualTo(GuestRequestLimiter.EVENT_STORE_ERROR)
        } finally {
            deadStore.destroy()
        }
    }

    @Test
    fun `이 요청이 넣은 기기만 보상으로 빼고 한 번만 뺀다`() {
        properties.a2.mode = RequestLimitMode.BLOCK
        inRequest()
        val limiter = limiter()
        val first = limiter.admit("device-1", emptyList()) { true }
        val again = limiter.admit("device-1", emptyList()) { true }

        again.release()
        assertThat(store.members.values.single()).containsExactly("device-1")
        first.release()
        assertThat(store.members.values.single()).isEmpty()
        limiter.admit("device-2", emptyList()) { true }
        first.release()

        assertThat(store.members.values.single()).containsExactly("device-2")
    }

    @Test
    fun `막힌 기기와 세지 않은 요청의 보상은 아무것도 하지 않는다`() {
        properties.a2.mode = RequestLimitMode.BLOCK
        properties.a2.maxRequests = 1
        inRequest()
        val limiter = limiter()
        limiter.admit("device-1", emptyList()) { true }

        val blocked = limiter.admit("device-2", emptyList()) { true }
        val existing = limiter.admit("started", emptyList()) { false }
        blocked.release()
        existing.release()

        assertThat(blocked.allowed).isFalse()
        assertThat(store.members.values.single()).containsExactly("device-1")
    }

    /** member 순번, 진행 중 토큰과 정리만 흉내 내는 가짜 저장소(만료와 지킴 키는 보지 않는다). */
    private class DistinctFakeStore : RequestLimitStore {
        val members = linkedMapOf<String, MutableList<String>>()
        val windows = mutableSetOf<Duration>()
        var hits = 0

        override fun hit(key: String, window: Duration): RequestLimitHit = error("A2는 횟수가 아니라 기기를 센다")

        val inflight = mutableMapOf<String, MutableSet<String>>()

        override fun hitDistinct(
            key: String,
            member: String,
            window: Duration,
            cap: Long,
            inflightKey: String?,
            inflightTtl: Duration,
            inflightToken: String?,
        ): RequestLimitHit {
            hits++
            windows += window
            val seen = members.getOrPut(key) { mutableListOf() }
            val existing = seen.indexOf(member)
            val order = if (existing >= 0) existing + 1L else seen.size + 1L
            val added = existing < 0 && order <= cap
            if (added) seen += member
            val tracked = order <= cap
            if (tracked && inflightKey != null && inflightToken != null) inflight.getOrPut(inflightKey) { mutableSetOf() } += inflightToken
            return RequestLimitHit(order, 1_000, added, tracked)
        }

        override fun releaseDistinct(
            key: String,
            member: String,
            inflightKey: String,
            inflightToken: String,
            guardKeys: List<String>,
        ): Boolean {
            val tokens = inflight[inflightKey]
            tokens?.remove(inflightToken)
            if (!tokens.isNullOrEmpty()) return false
            inflight.remove(inflightKey)
            return members[key]?.remove(member) ?: false
        }
    }

    private class RecordingLogger : StructuredLogger() {
        val warnings = mutableListOf<Pair<String, Map<String, Any?>>>()

        override fun warn(eventName: String, fields: Map<String, Any?>) {
            warnings += eventName to fields
        }
    }

    private companion object {
        const val SECRET = "test-only-bff-secret"
    }
}
