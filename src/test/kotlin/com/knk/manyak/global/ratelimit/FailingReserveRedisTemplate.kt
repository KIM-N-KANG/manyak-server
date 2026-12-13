package com.knk.manyak.global.ratelimit

import org.springframework.data.redis.RedisSystemException
import org.springframework.data.redis.connection.RedisConnection
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.connection.RedisScriptingCommands
import org.springframework.data.redis.core.StringRedisTemplate
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 게스트 체험 카운터 예약 스크립트(키 하나, 인자 하나, 키가 `guest_trial:`로 시작)만 시험이 정한 때 실패시키는 템플릿.
 * 다른 스크립트와 명령은 그대로 보낸다. RedisTemplate.execute는 Kotlin에서 오버라이드할 수 없어 연결의 스크립트 실행을 가로챈다.
 */
class FailingReserveRedisTemplate(factory: RedisConnectionFactory) : StringRedisTemplate() {
    @Volatile var failNext = false
    @Volatile private var pause: Pair<CountDownLatch, CountDownLatch>? = null

    init {
        connectionFactory = object : RedisConnectionFactory by factory {
            override fun getConnection(): RedisConnection = intercept(factory.connection, RedisConnection::class.java)
        }
        afterPropertiesSet()
    }

    private val hooks = ConcurrentLinkedQueue<() -> Unit>()

    /** 다음 예약 한 번을 [atReserve]를 내린 뒤 [release]까지 멈췄다가 실패시킨다. */
    fun pauseNextThenFail(atReserve: CountDownLatch, release: CountDownLatch) {
        pause = atReserve to release
    }

    /**
     * 예약이 들어오는 순서대로 하나씩 꺼내 예약 직전에 실행한다. 멈추거나(래치) 예외를 던져 실패시킬 수 있다.
     * 예외를 던지지 않으면 예약을 그대로 보낸다.
     */
    fun onReserve(vararg hook: () -> Unit) {
        hooks += hook
    }

    private fun <C : Any> intercept(target: C, type: Class<C>): C =
        type.cast(
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                if (method.name == "scriptingCommands") {
                    return@newProxyInstance intercept(method.invoke(target) as RedisScriptingCommands, RedisScriptingCommands::class.java)
                }
                if ((method.name == "evalSha" || method.name == "eval") && isReserve(args)) failIfAsked()
                try {
                    method.invoke(target, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            },
        )

    private fun isReserve(args: Array<Any?>?): Boolean {
        if (args == null || args.size != 4 || args[2] != 1) return false
        val keysAndArgs = args[3] as? Array<*> ?: return false
        val key = (keysAndArgs.firstOrNull() as? ByteArray)?.toString(Charsets.UTF_8) ?: return false
        return keysAndArgs.size == 2 && key.startsWith("guest_trial:")
    }

    private fun failIfAsked() {
        hooks.poll()?.invoke()
        pause?.let { (atReserve, release) ->
            pause = null
            atReserve.countDown()
            release.await(10, TimeUnit.SECONDS)
            throw RedisSystemException("시험용 예약 실패", null)
        }
        if (failNext) {
            failNext = false
            throw RedisSystemException("시험용 예약 실패", null)
        }
    }
}
