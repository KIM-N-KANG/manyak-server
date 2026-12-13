package com.knk.manyak.global.ratelimit

import io.lettuce.core.ClientOptions
import io.lettuce.core.SocketOptions
import org.springframework.beans.factory.DisposableBean
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import java.time.Duration

/** 고정 창 한 번의 결과. [count]는 이번 요청을 더한 창 안의 횟수, [remainingMillis]는 창이 끝날 때까지 남은 시간이다. */
data class RequestLimitHit(val count: Long, val remainingMillis: Long, val added: Boolean = false)

/** 상한 저장소. 서버 여러 대가 같은 값을 보도록 프로세스 밖에 둔다. */
interface RequestLimitStore {
    /** [key]의 창 안 횟수를 1 늘린다. 창은 키의 첫 요청에서 [window] 길이로 열린다. 실패하면 예외를 던진다. */
    fun hit(key: String, window: Duration): RequestLimitHit

    /**
     * [key]의 창에 [member]를 한 번만 넣고 그 member가 창에서 몇 번째인지를 [RequestLimitHit.count]로 돌려준다.
     * 같은 member는 몇 번을 불러도 처음 받은 순번을 다시 돌려줘 두 번 세지 않는다. 창은 키의 첫 member에서 [window] 길이로 열린다.
     * 창에 이미 [cap]개가 있으면 새 member는 넣지 않고 cap+1을 돌려준다(넘은 member로 키가 커지지 않게). 실패하면 예외를 던진다.
     * 이번 호출이 member를 넣었으면 [RequestLimitHit.added]가 true다.
     */
    fun hitDistinct(key: String, member: String, window: Duration, cap: Long): RequestLimitHit

    /**
     * [hitDistinct]로 넣은 [member]를 뺀다(보상). [guardKeys]가 하나라도 있으면 빼지 않는다. 확인과 삭제를 한 번에 해서,
     * 그 사이에 다른 요청이 같은 대상을 이미 쓴 경우(A2: 같은 기기의 다른 요청이 체험을 예약함)는 그대로 둔다. 뺐으면 true.
     * [guardKeys]는 [key]와 같은 Redis 서버에 있어야 한다. 실패하면 예외를 던진다.
     */
    fun releaseDistinct(key: String, member: String, guardKeys: List<String>): Boolean
}

/**
 * Redis 고정 창 카운터. 증가와 만료를 Lua 스크립트 하나로 원자 실행한다.
 *
 * 앱의 공용 Redis 연결과 같은 서버를 쓰되 연결을 따로 둔다. 공용 연결의 명령 제한 시간(운영 2초)을 그대로 쓰면 Redis가
 * 느릴 때 게스트 요청마다 그만큼 기다리므로, 연결과 명령 제한 시간을 [timeout]으로 짧게 둔다. 이 연결은 빈으로
 * 등록하지 않는다(RedisConnectionFactory 빈이 둘이 되면 Spring Boot 자동 설정이 꺼진다).
 */
class RedisRequestLimitStore(
    server: RedisStandaloneConfiguration,
    useSsl: Boolean,
    timeout: Duration,
) : RequestLimitStore, DisposableBean {

    private val connectionFactory = LettuceConnectionFactory(
        server,
        LettuceClientConfiguration.builder()
            .commandTimeout(timeout)
            .shutdownTimeout(Duration.ZERO)
            .clientOptions(
                ClientOptions.builder()
                    .socketOptions(SocketOptions.builder().connectTimeout(timeout).build())
                    // 연결이 끊긴 동안에는 명령을 쌓아 두지 않고 바로 실패시켜 요청이 제한 시간만큼 기다리지 않게 한다.
                    .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                    .build(),
            )
            .apply { if (useSsl) useSsl() }
            .build(),
    ).apply {
        afterPropertiesSet()
        start()
    }

    private val template = StringRedisTemplate(connectionFactory)

    override fun hit(key: String, window: Duration): RequestLimitHit {
        val result = template.execute(HIT_SCRIPT, listOf(key), window.toMillis().toString())
            ?: error("요청 제한 스크립트가 결과를 돌려주지 않았다")
        return RequestLimitHit(count = (result[0] as Number).toLong(), remainingMillis = (result[1] as Number).toLong())
    }

    override fun hitDistinct(key: String, member: String, window: Duration, cap: Long): RequestLimitHit {
        val result = template.execute(DISTINCT_SCRIPT, listOf(key), window.toMillis().toString(), member, cap.toString())
            ?: error("요청 제한 스크립트가 결과를 돌려주지 않았다")
        return RequestLimitHit(
            count = (result[0] as Number).toLong(),
            remainingMillis = (result[1] as Number).toLong(),
            added = (result[2] as Number).toLong() == 1L,
        )
    }

    override fun releaseDistinct(key: String, member: String, guardKeys: List<String>): Boolean =
        template.execute(RELEASE_SCRIPT, listOf(key) + guardKeys, member) == 1L

    override fun destroy() {
        connectionFactory.destroy()
    }

    private companion object {
        // 창 안 횟수를 늘리고 남은 시간(ms)을 함께 돌려준다. 만료가 없는 키(첫 요청, 또는 만료 설정 전에 끊긴 경우)는
        // 이번에 창을 연다. 창이 끝나면 키가 사라져 다음 요청이 새 창을 연다.
        @Suppress("UNCHECKED_CAST")
        val HIT_SCRIPT: DefaultRedisScript<List<Any>> = DefaultRedisScript<List<Any>>().apply {
            setResultType(List::class.java as Class<List<Any>>)
            setScriptText(
                """
                local count = redis.call('INCR', KEYS[1])
                local ttl = redis.call('PTTL', KEYS[1])
                if ttl < 0 then
                  redis.call('PEXPIRE', KEYS[1], ARGV[1])
                  ttl = tonumber(ARGV[1])
                end
                return {count, ttl}
                """.trimIndent(),
            )
        }

        // member의 순번을 돌려준다. 처음 보는 member는 창이 cap개 미만일 때만 다음 순번으로 넣는다. 넣은 키에 만료가 없으면
        // 이번에 창을 연다. 넣지 않았으면(cap 도달) 키가 없을 수도 있어 남은 시간은 창 길이로 돌려준다.
        @Suppress("UNCHECKED_CAST")
        val DISTINCT_SCRIPT: DefaultRedisScript<List<Any>> = DefaultRedisScript<List<Any>>().apply {
            setResultType(List::class.java as Class<List<Any>>)
            setScriptText(
                """
                local added = 0
                local order = tonumber(redis.call('HGET', KEYS[1], ARGV[2]))
                if not order then
                  order = redis.call('HLEN', KEYS[1]) + 1
                  if order <= tonumber(ARGV[3]) then
                    redis.call('HSET', KEYS[1], ARGV[2], order)
                    added = 1
                  end
                end
                local ttl = redis.call('PTTL', KEYS[1])
                if ttl == -1 then
                  redis.call('PEXPIRE', KEYS[1], ARGV[1])
                  ttl = tonumber(ARGV[1])
                elseif ttl < 0 then
                  ttl = tonumber(ARGV[1])
                end
                return {order, ttl, added}
                """.trimIndent(),
            )
        }

        // 지킴 키(KEYS[2..])가 하나도 없을 때만 member를 뺀다. 뺐으면 1.
        val RELEASE_SCRIPT: DefaultRedisScript<Long> = DefaultRedisScript<Long>().apply {
            setResultType(Long::class.java)
            setScriptText(
                """
                if #KEYS > 1 and redis.call('EXISTS', unpack(KEYS, 2)) > 0 then return 0 end
                return redis.call('HDEL', KEYS[1], ARGV[1])
                """.trimIndent(),
            )
        }
    }
}
