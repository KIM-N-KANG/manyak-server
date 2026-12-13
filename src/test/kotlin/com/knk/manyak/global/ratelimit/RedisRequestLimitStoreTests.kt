package com.knk.manyak.global.ratelimit

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import java.time.Duration
import java.util.UUID

/**
 * 고정 창 카운터를 실제 Redis(테스트 세션의 임베디드 Redis, EmbeddedRedisLauncherSessionListener)로 확인한다.
 * 서버 여러 대가 같은 키를 보도록 증가와 만료를 Lua 하나로 처리하는지가 핵심이다.
 */
class RedisRequestLimitStoreTests {

    private val port = System.getProperty("spring.data.redis.port").toInt()
    private val store = RedisRequestLimitStore(RedisStandaloneConfiguration("127.0.0.1", port), false, Duration.ofSeconds(1))
    private val otherServer = RedisRequestLimitStore(RedisStandaloneConfiguration("127.0.0.1", port), false, Duration.ofSeconds(1))
    private val key = "request_limit:TEST:${UUID.randomUUID()}"

    @AfterEach
    fun tearDown() {
        store.destroy()
        otherServer.destroy()
    }

    @Test
    fun `첫 요청이 창을 열고 남은 시간을 돌려준다`() {
        val hit = store.hit(key, Duration.ofMinutes(1))

        assertThat(hit.count).isEqualTo(1)
        assertThat(hit.remainingMillis).isBetween(59_000L, 60_000L)
    }

    @Test
    fun `같은 창 안에서는 횟수만 늘고 창 끝은 그대로다`() {
        val first = store.hit(key, Duration.ofMinutes(1))
        Thread.sleep(50)
        val second = store.hit(key, Duration.ofMinutes(1))

        assertThat(second.count).isEqualTo(2)
        assertThat(second.remainingMillis).isLessThan(first.remainingMillis)
    }

    @Test
    fun `서버가 달라도 같은 키를 함께 센다`() {
        store.hit(key, Duration.ofMinutes(1))
        otherServer.hit(key, Duration.ofMinutes(1))

        assertThat(store.hit(key, Duration.ofMinutes(1)).count).isEqualTo(3)
    }

    @Test
    fun `창이 끝나면 처음부터 다시 센다`() {
        repeat(3) { store.hit(key, Duration.ofMillis(300)) }

        Thread.sleep(450)
        val hit = store.hit(key, Duration.ofMillis(300))

        assertThat(hit.count).isEqualTo(1)
    }

    @Test
    fun `동시에 들어온 요청도 하나씩 센다`() {
        val threads = (1..8).map { Thread { repeat(25) { store.hit(key, Duration.ofMinutes(1)) } } }
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)

        assertThat(store.hit(key, Duration.ofMinutes(1)).count).isEqualTo(201)
    }
}
