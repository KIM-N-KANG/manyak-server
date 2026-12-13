package com.knk.manyak.global.ratelimit

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.util.unit.DataSize
import java.time.Duration

/**
 * A2(24시간 창, 10대)와 A4(64 KiB)도 켠 단계에서는 양수여야 한다([GuestRequestLimitPropertiesValidationTests]와 같은 규칙).
 * 끈 상한은 검사하지 않아 롤백(mode=off)을 막지 않는다.
 */
class GuestTrialAndBodyLimitValidationTests {

    private fun properties(configure: GuestRequestLimitProperties.() -> Unit = {}) =
        GuestRequestLimitProperties().apply(configure)

    @Test
    fun `A2와 A4의 기본값은 켜도 통과하고 기본 크기는 65,536바이트다`() {
        val defaults = properties {
            a2.mode = RequestLimitMode.OBSERVE
            a4.mode = RequestLimitMode.BLOCK
        }

        assertThatCode { defaults.validate() }.doesNotThrowAnyException()
        assertThat(defaults.a2.maxRequests).isEqualTo(10)
        assertThat(defaults.a2.window).isEqualTo(Duration.ofHours(24))
        assertThat(defaults.a4.maxSize.toBytes()).isEqualTo(65_536)
    }

    @ParameterizedTest
    @ValueSource(longs = [0, -1])
    fun `켠 A2의 창, 기기 수, 주소 불명 BFF 기기 수가 0 이하면 설정 이름과 함께 실패한다`(value: Long) {
        assertThatThrownBy {
            properties { a2.apply { mode = RequestLimitMode.BLOCK; window = Duration.ofMillis(value) } }.validate()
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("manyak.request-limit.a2.window")
        assertThatThrownBy {
            properties { a2.apply { mode = RequestLimitMode.OBSERVE; maxRequests = value } }.validate()
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("manyak.request-limit.a2.max-requests")
        assertThatThrownBy {
            properties { a2.apply { mode = RequestLimitMode.OBSERVE; unknownBffMaxRequests = value } }.validate()
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("manyak.request-limit.a2.unknown-bff-max-requests")
    }

    @Test
    fun `A2만 켜도 저장소 제한 시간을 검사한다`() {
        assertThatThrownBy {
            properties { a2.mode = RequestLimitMode.OBSERVE; storeTimeout = Duration.ZERO }.validate()
        }.hasMessageContaining("manyak.request-limit.store-timeout")
    }

    @ParameterizedTest
    @ValueSource(longs = [0, -1])
    fun `켠 A4의 본문 크기가 0 이하면 설정 이름과 함께 실패한다`(bytes: Long) {
        assertThatThrownBy {
            properties { a4.apply { mode = RequestLimitMode.OBSERVE; maxSize = DataSize.ofBytes(bytes) } }.validate()
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("manyak.request-limit.a4.max-size")
    }

    @Test
    fun `A4만 켜면 저장소를 쓰지 않으므로 저장소 제한 시간은 보지 않는다`() {
        assertThatCode {
            properties { a4.mode = RequestLimitMode.BLOCK; storeTimeout = Duration.ZERO }.validate()
        }.doesNotThrowAnyException()
    }

    @Test
    fun `끈 A2와 A4는 잘못된 값이어도 검사하지 않는다`() {
        assertThatCode {
            properties {
                a2.apply { window = Duration.ZERO; maxRequests = -1; unknownBffMaxRequests = 0 }
                a4.maxSize = DataSize.ofBytes(0)
            }.validate()
        }.doesNotThrowAnyException()
    }

    private val runner = ApplicationContextRunner()
        .withUserConfiguration(GuestRequestLimitPropertiesValidationTests.Collaborators::class.java, GuestRequestLimitConfig::class.java)

    @Test
    fun `켠 A2의 기기 수가 0이거나 켠 A4의 크기가 0이면 기동이 실패한다`() {
        runner.withPropertyValues("manyak.request-limit.a2.mode=observe", "manyak.request-limit.a2.max-requests=0")
            .run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure).rootCause().hasMessageContaining("manyak.request-limit.a2.max-requests")
            }
        runner.withPropertyValues("manyak.request-limit.a4.mode=block", "manyak.request-limit.a4.max-size=0KB")
            .run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure).rootCause().hasMessageContaining("manyak.request-limit.a4.max-size")
            }
    }

    @Test
    fun `설정 이름 그대로 A2와 A4 값이 바인딩된다`() {
        runner.withPropertyValues(
            "manyak.request-limit.a2.mode=block",
            "manyak.request-limit.a2.max-requests=3",
            "manyak.request-limit.a2.window=2h",
            "manyak.request-limit.a4.mode=observe",
            "manyak.request-limit.a4.max-size=32KB",
        ).run { context ->
            assertThat(context).hasNotFailed()
            val bound = context.getBean(GuestRequestLimitProperties::class.java)
            assertThat(bound.a2.mode).isEqualTo(RequestLimitMode.BLOCK)
            assertThat(bound.a2.maxRequests).isEqualTo(3)
            assertThat(bound.a2.window).isEqualTo(Duration.ofHours(2))
            assertThat(bound.a4.mode).isEqualTo(RequestLimitMode.OBSERVE)
            assertThat(bound.a4.maxSize.toBytes()).isEqualTo(32_768)
        }
    }
}
