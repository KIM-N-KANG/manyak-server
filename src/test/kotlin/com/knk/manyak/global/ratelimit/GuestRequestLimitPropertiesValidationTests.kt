package com.knk.manyak.global.ratelimit

import com.knk.manyak.global.observability.StructuredLogger
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import java.time.Duration

/**
 * 켠 상한(관측, 막기)의 창, 횟수, 주소 불명 BFF 횟수와 저장소 제한 시간은 양수여야 한다. 0이면 창이 바로 끝나 막지 못하고,
 * 음수면 저장소 오류로 늘 통과한다. 끈 상한은 검사하지 않아 롤백(mode=off)을 막지 않는다.
 */
class GuestRequestLimitPropertiesValidationTests {

    private fun properties(configure: GuestRequestLimitProperties.() -> Unit = {}) =
        GuestRequestLimitProperties().apply(configure)

    @Test
    fun `기본값은 통과한다`() {
        assertThatCode { properties().validate() }.doesNotThrowAnyException()
        assertThatCode {
            properties {
                a1.mode = RequestLimitMode.BLOCK
                a3.mode = RequestLimitMode.OBSERVE
            }.validate()
        }.doesNotThrowAnyException()
    }

    @Test
    fun `가장 작은 양수는 통과한다`() {
        assertThatCode {
            properties {
                storeTimeout = Duration.ofMillis(1)
                a1.apply { mode = RequestLimitMode.BLOCK; window = Duration.ofMillis(1); maxRequests = 1; unknownBffMaxRequests = 1 }
            }.validate()
        }.doesNotThrowAnyException()
    }

    @ParameterizedTest
    @ValueSource(longs = [0, -1])
    fun `켠 상한의 창이 0 이하면 설정 이름과 함께 실패한다`(millis: Long) {
        assertThatThrownBy {
            properties { a1.mode = RequestLimitMode.BLOCK; a1.window = Duration.ofMillis(millis) }.validate()
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("manyak.request-limit.a1.window")
    }

    @ParameterizedTest
    @ValueSource(longs = [0, -1])
    fun `켠 상한의 횟수가 0 이하면 설정 이름과 함께 실패한다`(value: Long) {
        assertThatThrownBy {
            properties { a3.mode = RequestLimitMode.OBSERVE; a3.maxRequests = value }.validate()
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("manyak.request-limit.a3.max-requests")
    }

    @ParameterizedTest
    @ValueSource(longs = [0, -1])
    fun `켠 상한의 주소 불명 BFF 횟수가 값이 있는데 0 이하면 실패한다`(value: Long) {
        assertThatThrownBy {
            properties { a1.mode = RequestLimitMode.OBSERVE; a1.unknownBffMaxRequests = value }.validate()
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("manyak.request-limit.a1.unknown-bff-max-requests")
    }

    @ParameterizedTest
    @ValueSource(longs = [0, -1])
    fun `상한을 하나라도 켰는데 저장소 제한 시간이 0 이하면 실패한다`(millis: Long) {
        assertThatThrownBy {
            properties { a3.mode = RequestLimitMode.BLOCK; storeTimeout = Duration.ofMillis(millis) }.validate()
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("manyak.request-limit.store-timeout")
    }

    @Test
    fun `끈 상한은 잘못된 값이어도 검사하지 않는다`() {
        assertThatCode {
            properties {
                storeTimeout = Duration.ZERO
                a1.apply { window = Duration.ofMillis(-1); maxRequests = 0; unknownBffMaxRequests = -1 }
                a3.apply { window = Duration.ZERO; maxRequests = -5 }
            }.validate()
        }.doesNotThrowAnyException()
    }

    @Test
    fun `잘못된 값이 여럿이면 모두 알린다`() {
        assertThatThrownBy {
            properties {
                a1.apply { mode = RequestLimitMode.BLOCK; window = Duration.ZERO; maxRequests = 0 }
                a3.apply { mode = RequestLimitMode.BLOCK; window = Duration.ofMillis(-1) }
            }.validate()
        }.hasMessageContaining("manyak.request-limit.a1.window")
            .hasMessageContaining("manyak.request-limit.a1.max-requests")
            .hasMessageContaining("manyak.request-limit.a3.window")
    }

    // 기동: 설정 바인딩부터 구성까지 실제 경로로 본다. Redis에는 연결하지 않는다(연결은 첫 명령 때 맺는다).
    private val runner = ApplicationContextRunner()
        .withUserConfiguration(Collaborators::class.java, GuestRequestLimitConfig::class.java)

    @Test
    fun `켠 상한의 창이 0ms면 기동이 실패한다`() {
        runner.withPropertyValues("manyak.request-limit.a1.mode=block", "manyak.request-limit.a1.window=0ms")
            .run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure).rootCause().hasMessageContaining("manyak.request-limit.a1.window")
            }
    }

    @Test
    fun `켠 상한의 횟수가 음수면 기동이 실패한다`() {
        runner.withPropertyValues("manyak.request-limit.a3.mode=observe", "manyak.request-limit.a3.max-requests=-1")
            .run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure).rootCause().hasMessageContaining("manyak.request-limit.a3.max-requests")
            }
    }

    @Test
    fun `끈 상한은 잘못된 값이어도 기동한다`() {
        runner.withPropertyValues("manyak.request-limit.a1.mode=off", "manyak.request-limit.a1.window=0ms", "manyak.request-limit.a1.max-requests=0")
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context).hasSingleBean(GuestRequestLimiter::class.java)
            }
    }

    @Configuration(proxyBeanMethods = false)
    class Collaborators {
        @Bean
        fun redisConnectionFactory(): RedisConnectionFactory = LettuceConnectionFactory(RedisStandaloneConfiguration("127.0.0.1", 1))

        @Bean
        fun structuredLogger(): StructuredLogger = StructuredLogger()

        @Bean
        fun meterRegistry(): MeterRegistry = SimpleMeterRegistry()
    }
}
