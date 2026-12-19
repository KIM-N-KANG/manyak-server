package com.knk.manyak.story.submission

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** 일괄 검수 설정의 기동 검증(MODERATION 6-1, 5-5-12 상한과 마감). 검증에 실패하면 빈 생성이 실패해 기동하지 않는다. */
class PublishBackfillSettingsTests {
    private val now = Instant.parse("2026-12-16T01:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private fun settings(enabled: Boolean = true, maxPending: Int = 2, deadline: String = now.plus(Duration.ofHours(12)).toString(),
                         failureStreak: Int = 5, poolSize: Int = 4, enqueueFailureLimit: Int = 20) =
        PublishBackfillSettings(enabled, maxPending, deadline, failureStreak, poolSize, clock, enqueueFailureLimit)

    @Test fun `기본값은 꺼짐이고 마감 없이도 기동한다`() {
        val defaults = settings(enabled = false, deadline = "")
        assertThat(defaults.enabled).isFalse()
        assertThat(defaults.deadline).isNull()
    }

    @Test fun `상한은 1 이상이고 슬롯 수보다 작아야 한다`() {
        assertThat(settings(maxPending = 3).maxPending).isEqualTo(3)
        assertThatThrownBy { settings(maxPending = 4) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { settings(maxPending = 0) }.isInstanceOf(IllegalArgumentException::class.java)
        // 꺼져 있어도 상한은 검증한다.
        assertThatThrownBy { settings(enabled = false, maxPending = 4, deadline = "") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test fun `켜면 마감이 있어야 하고 지금부터 24시간 안이어야 한다`() {
        assertThatThrownBy { settings(deadline = "") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { settings(deadline = now.plus(Duration.ofHours(25)).toString()) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { settings(deadline = "내일") }.isInstanceOf(RuntimeException::class.java)
        assertThat(settings(deadline = now.plus(Duration.ofHours(24)).toString()).deadline).isEqualTo(now.plus(Duration.ofHours(24)))
        assertThat(settings(deadline = "2026-12-16T19:00:00+09:00").deadline).isEqualTo(Instant.parse("2026-12-16T10:00:00Z"))
    }

    @Test fun `켜면 연속 실패 기준은 1 이상이어야 한다`() {
        assertThat(settings(failureStreak = 1).failureStreak).isEqualTo(1)
        assertThatThrownBy { settings(failureStreak = 0) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test fun `삽입 실패 상한은 기본 20이고 1 이상이어야 한다`() {
        assertThat(settings().enqueueFailureLimit).isEqualTo(20)
        assertThat(settings(enqueueFailureLimit = 1).enqueueFailureLimit).isEqualTo(1)
        assertThatThrownBy { settings(enqueueFailureLimit = 0) }.isInstanceOf(IllegalArgumentException::class.java)
        // 꺼져 있어도 검증한다.
        assertThatThrownBy { settings(enabled = false, deadline = "", enqueueFailureLimit = 0) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test fun `대상 목록은 쉼표로 나눈 표준 UUID이고 비었거나 하나라도 틀리면 없음으로 본다`() {
        val a = "0b0b0b0b-0000-4000-8000-00000000000a"
        val b = "0B0B0B0B-0000-4000-8000-00000000000B"
        assertThat(PublishBackfillSettings.parseTargets(" $a , $b ,$a")).containsExactlyInAnyOrder(
            java.util.UUID.fromString(a), java.util.UUID.fromString(b))
        listOf("", "   ", "\t", "not-a-uuid", "$a,not-a-uuid", "$a,", ",$a", "$a,,$b", "$a;$b", "1-1-1-1-1", "${a}0").forEach {
            assertThat(PublishBackfillSettings.parseTargets(it)).describedAs(it).isNull()
        }
        val max = (1..PublishBackfillSettings.MAX_TARGETS).joinToString(",") { "00000000-0000-4000-8000-%012d".format(it) }
        assertThat(PublishBackfillSettings.parseTargets(max)).hasSize(PublishBackfillSettings.MAX_TARGETS)
        assertThat(PublishBackfillSettings.parseTargets("$max,$a")).isNull()
    }

    @Test fun `대상 목록이 틀려도 기동은 막지 않고 dry run은 기본 꺼짐이다`() {
        val invalid = PublishBackfillSettings(true, 2, now.plus(Duration.ofHours(12)).toString(), 5, 4, clock, 20, "not-a-uuid")
        assertThat(invalid.targetIds).isNull()
        assertThat(invalid.dryRun).isFalse()
        assertThat(settings().targetIds).isNull()
    }
}
