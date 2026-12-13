package com.knk.manyak.global.ratelimit

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A2가 쓰는 서로 다른 member 세기를 실제 Redis(테스트 세션의 임베디드 Redis)로 확인한다.
 * 같은 기기는 몇 번, 몇 대의 서버에서, 동시에 와도 한 번만 세는지가 핵심이다.
 */
class RedisRequestLimitStoreDistinctTests {

    private val port = System.getProperty("spring.data.redis.port").toInt()
    private val store = RedisRequestLimitStore(RedisStandaloneConfiguration("127.0.0.1", port), false, Duration.ofSeconds(1))
    private val otherServer = RedisRequestLimitStore(RedisStandaloneConfiguration("127.0.0.1", port), false, Duration.ofSeconds(1))
    private val connection = LettuceConnectionFactory(RedisStandaloneConfiguration("127.0.0.1", port)).apply {
        afterPropertiesSet()
        start()
    }
    private val redis = StringRedisTemplate(connection)
    private val key = "request_limit:TEST:${UUID.randomUUID()}"

    @AfterEach
    fun tearDown() {
        redis.delete(key)
        store.destroy()
        otherServer.destroy()
        connection.destroy()
    }

    @Test
    fun `서로 다른 member는 들어온 순번을 받고 첫 member가 창을 연다`() {
        val first = store.hitDistinct(key, "device-1", Duration.ofHours(24), 10)
        val second = store.hitDistinct(key, "device-2", Duration.ofHours(24), 10)

        assertThat(first.count).isEqualTo(1)
        assertThat(second.count).isEqualTo(2)
        assertThat(first.remainingMillis).isBetween(Duration.ofHours(24).toMillis() - 1_000, Duration.ofHours(24).toMillis())
        assertThat(redis.getExpire(key, TimeUnit.SECONDS)).isBetween(86_390L, 86_400L)
    }

    @Test
    fun `같은 member는 다시 와도 처음 순번이고 세지 않는다`() {
        store.hitDistinct(key, "device-1", Duration.ofHours(24), 10)
        store.hitDistinct(key, "device-2", Duration.ofHours(24), 10)

        val again = store.hitDistinct(key, "device-1", Duration.ofHours(24), 10)

        assertThat(again.count).isEqualTo(1)
        assertThat(redis.opsForHash<String, String>().size(key)).isEqualTo(2)
    }

    @Test
    fun `창이 cap개로 차면 새 member는 넣지 않고 cap+1을 받는다`() {
        (1..10).forEach { assertThat(store.hitDistinct(key, "device-$it", Duration.ofHours(24), 10).count).isEqualTo(it.toLong()) }

        val eleventh = store.hitDistinct(key, "device-11", Duration.ofHours(24), 10)
        val twelfth = store.hitDistinct(key, "device-12", Duration.ofHours(24), 10)
        val eleventhAgain = store.hitDistinct(key, "device-11", Duration.ofHours(24), 10)

        assertThat(eleventh.count).isEqualTo(11)
        assertThat(twelfth.count).isEqualTo(11)
        assertThat(eleventhAgain.count).isEqualTo(11)
        assertThat(redis.opsForHash<String, String>().size(key)).isEqualTo(10)
        assertThat(store.hitDistinct(key, "device-10", Duration.ofHours(24), 10).count).isEqualTo(10)
    }

    @Test
    fun `창이 끝나면 처음부터 다시 센다`() {
        (1..3).forEach { store.hitDistinct(key, "device-$it", Duration.ofMillis(300), 3) }
        assertThat(store.hitDistinct(key, "device-4", Duration.ofMillis(300), 3).count).isEqualTo(4)

        Thread.sleep(450)

        assertThat(store.hitDistinct(key, "device-4", Duration.ofMillis(300), 3).count).isEqualTo(1)
    }

    @Test
    fun `서버가 달라도 같은 집합을 함께 센다`() {
        store.hitDistinct(key, "device-1", Duration.ofHours(24), 10)
        otherServer.hitDistinct(key, "device-2", Duration.ofHours(24), 10)

        assertThat(otherServer.hitDistinct(key, "device-1", Duration.ofHours(24), 10).count).isEqualTo(1)
        assertThat(store.hitDistinct(key, "device-3", Duration.ofHours(24), 10).count).isEqualTo(3)
    }

    @Test
    fun `같은 member가 여러 서버에서 동시에 와도 한 번만 센다`() {
        val pool = Executors.newFixedThreadPool(16)
        val start = CountDownLatch(1)
        try {
            val results = (1..32).map { i ->
                pool.submit<Long> {
                    start.await()
                    (if (i % 2 == 0) store else otherServer).hitDistinct(key, "same-device", Duration.ofHours(24), 10).count
                }
            }
            start.countDown()

            assertThat(results.map { it.get(10, TimeUnit.SECONDS) }).containsOnly(1L)
            assertThat(redis.opsForHash<String, String>().size(key)).isEqualTo(1)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `처음 넣은 호출만 added이고 다시 오거나 cap을 넘으면 added가 아니다`() {
        assertThat(store.hitDistinct(key, "device-1", Duration.ofHours(24), 1).added).isTrue()
        assertThat(store.hitDistinct(key, "device-1", Duration.ofHours(24), 1).added).isFalse()
        assertThat(store.hitDistinct(key, "device-2", Duration.ofHours(24), 1).added).isFalse()
    }

    @Test
    fun `진행 중 수는 집합에 있는 member를 허가할 때마다 오르고 만료가 붙는다`() {
        val inflight = "$key:inflight:device-1"

        store.hitDistinct(key, "device-1", Duration.ofHours(24), 1, inflight, Duration.ofMinutes(5))
        store.hitDistinct(key, "device-1", Duration.ofHours(24), 1, inflight, Duration.ofMinutes(5))
        store.hitDistinct(key, "device-2", Duration.ofHours(24), 1, "$key:inflight:device-2", Duration.ofMinutes(5))

        assertThat(redis.opsForValue().get(inflight)).isEqualTo("2")
        assertThat(redis.getExpire(inflight, TimeUnit.SECONDS)).isBetween(290L, 300L)
        assertThat(redis.hasKey("$key:inflight:device-2")).isFalse()
        redis.delete(inflight)
    }

    @Test
    fun `정리는 진행 중 수를 내리고 0이 되고 지킴 키가 없을 때만 member를 뺀다`() {
        val guard = "guest_trial:TEST:${UUID.randomUUID()}"
        val inflight1 = "$key:inflight:device-1"
        val inflight2 = "$key:inflight:device-2"
        repeat(2) { store.hitDistinct(key, "device-1", Duration.ofHours(24), 10, inflight1, Duration.ofMinutes(5)) }
        store.hitDistinct(key, "device-2", Duration.ofHours(24), 10, inflight2, Duration.ofMinutes(5))
        try {
            assertThat(store.releaseDistinct(key, "device-1", inflight1, listOf(guard))).isFalse()
            assertThat(redis.opsForHash<String, String>().keys(key)).contains("device-1")
            assertThat(store.releaseDistinct(key, "device-1", inflight1, listOf(guard))).isTrue()
            redis.opsForValue().set(guard, "1")
            assertThat(store.releaseDistinct(key, "device-2", inflight2, listOf(guard))).isFalse()

            assertThat(redis.opsForHash<String, String>().keys(key)).containsExactly("device-2")
            assertThat(redis.hasKey(inflight1)).isFalse()
            assertThat(redis.hasKey(inflight2)).isFalse()
        } finally {
            redis.delete(guard)
        }
    }

    @Test
    fun `진행 중 키가 만료된 뒤의 정리는 0으로 보고 지킴 키가 없으면 뺀다`() {
        val inflight = "$key:inflight:device-1"
        store.hitDistinct(key, "device-1", Duration.ofHours(24), 10, inflight, Duration.ofMillis(50))

        Thread.sleep(150)

        assertThat(redis.hasKey(inflight)).isFalse()
        assertThat(store.releaseDistinct(key, "device-1", inflight, emptyList())).isTrue()
        assertThat(redis.hasKey(inflight)).isFalse()
    }
}
