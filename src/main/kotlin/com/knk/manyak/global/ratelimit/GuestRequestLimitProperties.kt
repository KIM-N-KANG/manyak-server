package com.knk.manyak.global.ratelimit

import org.springframework.boot.context.properties.ConfigurationProperties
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

    /** A3: 익명 피드백, 요청자 주소별 1시간 고정 창 5회. */
    var a3: LimitSettings = LimitSettings.of(maxRequests = 5, window = Duration.ofHours(1))

    fun settings(id: GuestRequestLimitId): LimitSettings = when (id) {
        GuestRequestLimitId.A1 -> a1
        GuestRequestLimitId.A3 -> a3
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

/** 상한별 단계(BACKEND 1-8 5). 관측은 초과를 판정하고 기록만 하며 요청은 그대로 처리한다. */
enum class RequestLimitMode(val tag: String) {
    OFF("off"),
    OBSERVE("observe"),
    BLOCK("block"),
}

/** 서버 상한 ID(BACKEND 1-8 2). 로그와 지표의 상한 ID로 그대로 쓴다. */
enum class GuestRequestLimitId {
    A1,
    A3,
}
