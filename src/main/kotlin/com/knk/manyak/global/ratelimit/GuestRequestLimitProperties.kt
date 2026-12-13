package com.knk.manyak.global.ratelimit

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.util.unit.DataSize
import java.time.Duration

/**
 * 게스트 요청 제한 설정(BACKEND 3-7). 상한의 의미와 후보값은 BACKEND 1-8에 있다.
 *
 * 값은 요청마다 읽는다. 필드를 바꾸면 다음 요청부터 반영된다(테스트가 컨텍스트를 새로 만들지 않고 단계를 바꾼다).
 * 상한을 하나 더할 때는 [GuestRequestLimitId]에 ID를 더하고 여기에 같은 이름의 설정과 [settings] 분기를 더한다.
 */
@ConfigurationProperties("manyak.request-limit")
class GuestRequestLimitProperties {
    /** 웹 BFF와 같은 공유 비밀. 비어 있으면 모든 요청을 연결 주소로 판정한다. 비밀값이라 로그와 응답에 넣지 않는다. */
    var bffSharedSecret: String = ""

    /** 상한 저장소(Redis) 호출 제한 시간. 넘으면 판정을 건너뛰고 요청을 처리한다. */
    var storeTimeout: Duration = Duration.ofMillis(200)

    /** A1: 게스트 AI 경로의 합, 요청자 주소별 1분 고정 창 20회. */
    var a1: LimitSettings = LimitSettings.of(maxRequests = 20, window = Duration.ofMinutes(1))

    /**
     * A2: 새 기기의 게스트 체험 첫 예약, 요청자 주소별로 주소의 첫 새 기기부터 24시간에 10대.
     * [LimitSettings.maxRequests]는 기기 수다.
     */
    var a2: LimitSettings = LimitSettings.of(maxRequests = 10, window = Duration.ofHours(24))

    /** A3: 익명 피드백, 요청자 주소별 1시간 고정 창 5회. */
    var a3: LimitSettings = LimitSettings.of(maxRequests = 5, window = Duration.ofHours(1))

    /** A4: 게스트 요청의 본문 크기, 요청마다 64 KiB. */
    var a4: BodyLimitSettings = BodyLimitSettings()

    /**
     * 켠 상한(관측, 막기)의 창, 횟수, 주소 불명 BFF 횟수(값이 있을 때), 본문 크기와 저장소 제한 시간이 양수인지 본다. 기동 때 부른다.
     * 창이 0이면 키가 바로 만료돼 막지 못하고, 음수면 저장소 오류로 늘 통과하므로 잘못된 값으로 뜨지 않게 한다.
     * 본문 크기가 0이면 본문이 있는 게스트 요청을 모두 413으로 끝내므로 같이 막는다.
     * 끈 상한은 보지 않는다. 문제가 된 설정을 끔으로 바꾸는 롤백이 막히지 않게 하려는 것이다.
     */
    fun validate() {
        val problems = buildList {
            val active = COUNTED.filter { settings(it).mode != RequestLimitMode.OFF }
            if (active.isNotEmpty() && !storeTimeout.isPositive) add("$PREFIX.store-timeout=$storeTimeout")
            active.forEach { id ->
                val name = "$PREFIX.${id.name.lowercase()}"
                val limit = settings(id)
                if (!limit.window.isPositive) add("$name.window=${limit.window}")
                if (limit.maxRequests <= 0) add("$name.max-requests=${limit.maxRequests}")
                limit.unknownBffMaxRequests?.takeIf { it <= 0 }?.let { add("$name.unknown-bff-max-requests=$it") }
            }
            if (a4.mode != RequestLimitMode.OFF && a4.maxSize.toBytes() <= 0) add("$PREFIX.a4.max-size=${a4.maxSize}")
        }
        check(problems.isEmpty()) { "게스트 요청 제한을 켠 상한의 설정은 양수여야 합니다: ${problems.joinToString(", ")}" }
    }

    /** 횟수 상한(A1, A2, A3)의 설정. A4는 횟수가 아니라 [a4]의 본문 크기다. */
    fun settings(id: GuestRequestLimitId): LimitSettings = when (id) {
        GuestRequestLimitId.A1 -> a1
        GuestRequestLimitId.A2 -> a2
        GuestRequestLimitId.A3 -> a3
        GuestRequestLimitId.A4 -> throw IllegalArgumentException("A4는 횟수 상한이 아니다")
    }

    private companion object {
        const val PREFIX = "manyak.request-limit"
        val COUNTED = listOf(GuestRequestLimitId.A1, GuestRequestLimitId.A2, GuestRequestLimitId.A3)
    }

    class LimitSettings {
        /** 기본은 끔(BACKEND 3-7). 막기를 기본값으로 두지 않는다. */
        var mode: RequestLimitMode = RequestLimitMode.OFF
        var maxRequests: Long = 0
        var window: Duration = Duration.ZERO

        /** 주소 불명 BFF 묶음의 횟수. 비어 있으면 [maxRequests]와 같다. */
        var unknownBffMaxRequests: Long? = null

        fun maxRequestsFor(address: RequesterAddress): Long =
            if (address.source == RequesterAddress.Source.UNKNOWN_BFF) unknownBffMaxRequests ?: maxRequests else maxRequests

        companion object {
            fun of(maxRequests: Long, window: Duration) = LimitSettings().apply {
                this.maxRequests = maxRequests
                this.window = window
            }
        }
    }
}

class BodyLimitSettings {
    /** 기본은 끔(BACKEND 3-7). */
    var mode: RequestLimitMode = RequestLimitMode.OFF
    var maxSize: DataSize = DataSize.ofKilobytes(64)
}

/** 상한별 단계(BACKEND 1-8 5). 관측은 초과를 판정하고 기록만 하며 요청은 그대로 처리한다. */
enum class RequestLimitMode(val tag: String) {
    OFF("off"),
    OBSERVE("observe"),
    BLOCK("block"),
}

/** 서버 상한 ID(BACKEND 1-8 2). 로그와 지표의 상한 ID로 그대로 쓴다. */
enum class GuestRequestLimitId {
    A1,
    A2,
    A3,
    A4,
}
