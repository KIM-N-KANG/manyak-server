package com.knk.manyak.global.ratelimit

import com.knk.manyak.global.observability.StructuredLogger
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.mock.web.MockHttpServletRequest
import java.net.ServerSocket
import java.time.Duration

/**
 * 게스트 요청 제한의 판정 규칙(BACKEND 1-8). 저장소는 대부분 가짜를 쓰고, 저장소 장애만 닫힌 포트의 실제 Redis 저장소로 본다.
 * 실제 Redis와 HTTP 경로는 [GuestRequestLimitIntegrationTests]가 본다.
 */
class GuestRequestLimiterTests {

    private val properties = GuestRequestLimitProperties().apply { bffSharedSecret = SECRET }
    private val store = FakeStore()
    private val logger = RecordingLogger()
    private val meters = SimpleMeterRegistry()
    private var member = false

    private fun limiter(store: RequestLimitStore = this.store) = GuestRequestLimiter(
        properties = properties,
        resolver = RequesterAddressResolver(properties),
        store = store,
        hasher = RequesterAddressHasher("test-pepper"),
        logger = logger,
        meterRegistry = meters,
        guestPolicy = { !member },
    )

    private fun request(
        method: String = "POST",
        path: String = "/api/v1/chats/c1/turns/stream",
        remote: String = "203.0.113.7",
        secret: String? = null,
        clientIp: String? = null,
    ) = MockHttpServletRequest(method, path).apply {
        remoteAddr = remote
        secret?.let { addHeader(RequesterAddressResolver.BFF_SECRET_HEADER, it) }
        clientIp?.let { addHeader(RequesterAddressResolver.CLIENT_IP_HEADER, it) }
    }

    private fun count(limit: String, mode: String, result: String): Double =
        meters.find(GuestRequestLimitMeters.DECISIONS).tags("limit", limit, "mode", mode, "result", result).counter()?.count() ?: 0.0

    @Test
    fun `끔 단계면 세지 않고 통과한다`() {
        val limiter = limiter()

        repeat(25) { assertThat(limiter.check(request())).isEqualTo(GuestRequestLimitVerdict.Pass) }

        assertThat(store.hits).isZero()
    }

    @Test
    fun `대상 경로가 아니면 세지 않는다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        val limiter = limiter()

        repeat(25) { assertThat(limiter.check(request(method = "GET", path = "/api/v1/stories"))).isEqualTo(GuestRequestLimitVerdict.Pass) }
        // 같은 경로라도 메서드가 다르면 대상이 아니다.
        assertThat(limiter.check(request(method = "GET", path = "/api/v1/chats/c1/turns/stream"))).isEqualTo(GuestRequestLimitVerdict.Pass)

        assertThat(store.hits).isZero()
    }

    @Test
    fun `막기 단계에서 한도 직전과 도달은 통과하고 초과하면 거절한다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        store.ttlMillis = 41_200
        val limiter = limiter()

        repeat(20) { assertThat(limiter.check(request())).isEqualTo(GuestRequestLimitVerdict.Pass) }
        val verdict = limiter.check(request())

        assertThat(verdict).isEqualTo(GuestRequestLimitVerdict.Reject(GuestRequestLimitId.A1, 42))
        assertThat(count("A1", "block", "allowed")).isEqualTo(20.0)
        assertThat(count("A1", "block", "blocked")).isEqualTo(1.0)
        val exceeded = logger.warnings.single { it.first == GuestRequestLimiter.EVENT_EXCEEDED }.second
        assertThat(exceeded).containsEntry("limit_id", "A1").containsEntry("mode", "block")
            .containsEntry("route", "/api/v1/chats/{chatId}/turns/stream")
            .containsEntry("requester_source", "connection")
        assertThat(exceeded["requester_hash"] as String).startsWith(RequesterAddressHasher.PREFIX)
        assertThat(logger.warnings.toString()).doesNotContain("203.0.113.7")
    }

    @Test
    fun `게스트 AI 경로는 경로가 달라도 같은 주소의 합으로 센다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        val limiter = limiter()
        val paths = listOf(
            "/api/v1/chats/c1/turns/stream",
            "/api/v1/chats/c1/turns/regenerate/stream",
            "/api/v1/chats/c1/turns/edit/stream",
            "/api/v1/chats/c1/turns/7/choices",
            "/api/v1/stories/simple/storylines",
            "/api/v1/stories/simple",
        )

        repeat(20) { assertThat(limiter.check(request(path = paths[it % paths.size]))).isEqualTo(GuestRequestLimitVerdict.Pass) }

        assertThat(limiter.check(request(path = "/api/v1/stories/simple"))).isInstanceOf(GuestRequestLimitVerdict.Reject::class.java)
        assertThat(store.keys()).hasSize(1)
    }

    @Test
    fun `관측 단계는 초과를 기록만 하고 통과시킨다`() {
        properties.a1.mode = RequestLimitMode.OBSERVE
        val limiter = limiter()

        repeat(21) { assertThat(limiter.check(request())).isEqualTo(GuestRequestLimitVerdict.Pass) }

        assertThat(count("A1", "observe", "allowed")).isEqualTo(20.0)
        assertThat(count("A1", "observe", "observed")).isEqualTo(1.0)
        assertThat(logger.warnings.filter { it.first == GuestRequestLimiter.EVENT_EXCEEDED }).hasSize(1)
            .allSatisfy { assertThat(it.second).containsEntry("mode", "observe") }
    }

    @Test
    fun `유효한 회원 토큰 요청은 막기 단계에서도 세지 않는다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        val limiter = limiter()
        repeat(21) { limiter.check(request()) }
        val countedBefore = store.hits

        member = true
        repeat(30) { assertThat(limiter.check(request())).isEqualTo(GuestRequestLimitVerdict.Pass) }

        assertThat(store.hits).isEqualTo(countedBefore)
    }

    @Test
    fun `피드백 상한은 1시간 창에 5회다`() {
        properties.a3.mode = RequestLimitMode.BLOCK
        val limiter = limiter()

        repeat(5) { assertThat(limiter.check(request(path = "/api/v1/feedbacks"))).isEqualTo(GuestRequestLimitVerdict.Pass) }
        val verdict = limiter.check(request(path = "/api/v1/feedbacks"))

        assertThat(verdict).isInstanceOf(GuestRequestLimitVerdict.Reject::class.java)
        assertThat((verdict as GuestRequestLimitVerdict.Reject).limitId).isEqualTo(GuestRequestLimitId.A3)
        assertThat(store.windows.single()).isEqualTo(Duration.ofHours(1))
    }

    @Test
    fun `피드백과 게스트 AI 경로는 따로 센다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        properties.a3.mode = RequestLimitMode.BLOCK
        val limiter = limiter()

        repeat(20) { limiter.check(request()) }

        assertThat(limiter.check(request(path = "/api/v1/feedbacks"))).isEqualTo(GuestRequestLimitVerdict.Pass)
    }

    @Test
    fun `주소 불명 BFF 요청은 하나의 묶음으로 세고 요청마다 경고와 지표를 남긴다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        val limiter = limiter()

        repeat(11) { assertThat(limiter.check(request(secret = SECRET))).isEqualTo(GuestRequestLimitVerdict.Pass) }
        repeat(9) { assertThat(limiter.check(request(secret = SECRET, clientIp = "bad-$it"))).isEqualTo(GuestRequestLimitVerdict.Pass) }
        val verdict = limiter.check(request(secret = SECRET, clientIp = "still-bad", remote = "203.0.113.99"))

        assertThat(verdict).isInstanceOf(GuestRequestLimitVerdict.Reject::class.java)
        assertThat(store.keys()).containsExactly("request_limit:A1:${RequesterAddress.UNKNOWN_BFF_KEY}")
        val unknown = meters.find(GuestRequestLimitMeters.UNKNOWN_BFF).counters().sumOf { it.count() }
        assertThat(unknown).isEqualTo(21.0)
        assertThat(logger.warnings.count { it.first == GuestRequestLimiter.EVENT_UNKNOWN_BFF }).isEqualTo(21)
        assertThat(logger.warnings.toString()).doesNotContain("bad-").doesNotContain(SECRET)
    }

    @Test
    fun `주소 불명 BFF 묶음의 횟수를 따로 정할 수 있다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        properties.a1.unknownBffMaxRequests = 3
        val limiter = limiter()

        repeat(3) { assertThat(limiter.check(request(secret = SECRET))).isEqualTo(GuestRequestLimitVerdict.Pass) }

        assertThat(limiter.check(request(secret = SECRET))).isInstanceOf(GuestRequestLimitVerdict.Reject::class.java)
        // 주소가 있는 요청은 주소별 상한을 그대로 쓴다.
        assertThat(limiter.check(request(secret = SECRET, clientIp = "198.51.100.1"))).isEqualTo(GuestRequestLimitVerdict.Pass)
    }

    @Test
    fun `주소 불명 BFF 경고는 끔 단계에서도 남긴다`() {
        val limiter = limiter()

        limiter.check(request(secret = SECRET))

        assertThat(logger.warnings.map { it.first }).containsExactly(GuestRequestLimiter.EVENT_UNKNOWN_BFF)
        assertThat(store.hits).isZero()
    }

    @Test
    fun `BFF 주소별로 따로 센다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        val limiter = limiter()

        repeat(20) {
            assertThat(limiter.check(request(secret = SECRET, clientIp = "198.51.100.1"))).isEqualTo(GuestRequestLimitVerdict.Pass)
            assertThat(limiter.check(request(secret = SECRET, clientIp = "198.51.100.2"))).isEqualTo(GuestRequestLimitVerdict.Pass)
        }

        assertThat(store.keys()).hasSize(2)
    }

    @Test
    fun `창의 남은 시간을 초 단위로 올림하고 최소 1초로 둔다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        val limiter = limiter()
        repeat(20) { limiter.check(request()) }

        store.ttlMillis = 1
        assertThat(limiter.check(request())).isEqualTo(GuestRequestLimitVerdict.Reject(GuestRequestLimitId.A1, 1))
        store.ttlMillis = 60_000
        assertThat(limiter.check(request())).isEqualTo(GuestRequestLimitVerdict.Reject(GuestRequestLimitId.A1, 60))
        store.ttlMillis = 0
        assertThat(limiter.check(request())).isEqualTo(GuestRequestLimitVerdict.Reject(GuestRequestLimitId.A1, 1))
    }

    @Test
    fun `상한 저장소에 연결할 수 없으면 막기 단계에서도 통과시키고 경고와 지표를 남긴다`() {
        properties.a1.mode = RequestLimitMode.BLOCK
        properties.storeTimeout = Duration.ofMillis(200)
        val deadPort = ServerSocket(0).use { it.localPort }
        val deadStore = RedisRequestLimitStore(RedisStandaloneConfiguration("127.0.0.1", deadPort), false, properties.storeTimeout)
        try {
            val limiter = limiter(deadStore)

            val started = System.nanoTime()
            repeat(3) { assertThat(limiter.check(request())).isEqualTo(GuestRequestLimitVerdict.Pass) }
            val elapsed = Duration.ofNanos(System.nanoTime() - started)

            assertThat(elapsed).isLessThan(Duration.ofSeconds(3))
            assertThat(count("A1", "block", "store_error")).isEqualTo(3.0)
            assertThat(logger.warnings.filter { it.first == GuestRequestLimiter.EVENT_STORE_ERROR }).hasSize(3)
                .allSatisfy { assertThat(it.second).containsEntry("limit_id", "A1").containsKey("error") }
        } finally {
            deadStore.destroy()
        }
    }

    /** 키별 횟수만 세는 가짜 저장소. 남은 시간은 테스트가 정한다. */
    private class FakeStore : RequestLimitStore {
        private val counts = linkedMapOf<String, Long>()
        val windows = mutableSetOf<Duration>()
        var ttlMillis = 30_000L
        var hits = 0

        fun keys(): Set<String> = counts.keys

        override fun hit(key: String, window: Duration): RequestLimitHit {
            hits++
            windows += window
            val count = (counts[key] ?: 0L) + 1
            counts[key] = count
            return RequestLimitHit(count, ttlMillis)
        }

        private val members = linkedMapOf<String, MutableList<String>>()

        override fun hitDistinct(key: String, member: String, window: Duration, cap: Long, inflightKey: String?, inflightTtl: Duration, inflightToken: String?): RequestLimitHit {
            hits++
            windows += window
            val seen = members.getOrPut(key) { mutableListOf() }
            val order = seen.indexOf(member).takeIf { it >= 0 }?.plus(1)
                ?: (seen.size + 1).also { if (it <= cap) seen += member }
            return RequestLimitHit(order.toLong(), ttlMillis)
        }

        override fun releaseDistinct(key: String, member: String, inflightKey: String, inflightToken: String, guardKeys: List<String>): Boolean =
            members[key]?.remove(member) ?: false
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
