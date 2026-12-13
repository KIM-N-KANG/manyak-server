package com.knk.manyak.global.ratelimit

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * 알림 규칙의 increase()가 첫 위반 건을 놓치지 않도록 지표 계열이 처음부터 0으로 있어야 한다(SRE, manyak-terraform 알림 규칙).
 * 기대 계열은 상한마다 observe{allowed, observed, store_error}, block{allowed, blocked, store_error}와
 * unknown BFF{missing, invalid}다. 실제 앱 컨텍스트에 등록되는지는 [GuestRequestLimitIntegrationTests]가 본다.
 */
class GuestRequestLimitMetersTests {

    @Test
    fun `기동 때 모든 판정 계열과 주소 불명 BFF 계열을 0으로 등록한다`() {
        val registry = SimpleMeterRegistry()

        GuestRequestLimitMeters().bindTo(registry)

        assertThat(decisionSeries(registry)).containsExactlyInAnyOrderElementsOf(EXPECTED_DECISIONS)
        assertThat(registry.find(GuestRequestLimitMeters.DECISIONS).counters()).allSatisfy { assertThat(it.count()).isZero() }
        assertThat(unknownBffSeries(registry)).containsExactlyInAnyOrder("missing", "invalid")
        assertThat(registry.find(GuestRequestLimitMeters.UNKNOWN_BFF).counters()).allSatisfy { assertThat(it.count()).isZero() }
    }

    companion object {
        val EXPECTED_DECISIONS: List<String> = listOf("A1", "A2", "A3").flatMap { limit ->
            listOf("allowed", "observed", "store_error").map { "$limit/observe/$it" } +
                listOf("allowed", "blocked", "store_error").map { "$limit/block/$it" }
        } +
            // A4는 상한 저장소를 쓰지 않아(본문 크기만 잼) 저장소 장애 판정이 생길 수 없으므로 store_error 계열이 없다.
            listOf("A4/observe/allowed", "A4/observe/observed", "A4/block/allowed", "A4/block/blocked")

        fun decisionSeries(registry: MeterRegistry): List<String> =
            registry.find(GuestRequestLimitMeters.DECISIONS).counters()
                .map { "${it.id.getTag("limit")}/${it.id.getTag("mode")}/${it.id.getTag("result")}" }

        fun unknownBffSeries(registry: MeterRegistry): List<String?> =
            registry.find(GuestRequestLimitMeters.UNKNOWN_BFF).counters().map { it.id.getTag("reason") }
    }
}
