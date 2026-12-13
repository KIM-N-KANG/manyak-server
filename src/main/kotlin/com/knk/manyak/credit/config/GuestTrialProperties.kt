package com.knk.manyak.credit.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration

/**
 * 게스트 체험 스위치(PAYMENT 4-1-4, BACKEND 3). 한도값(`manyak.guest-trial.*-limit`)은 회원 체험 예약과 가입 스냅샷도 같이 쓰므로
 * 게스트 체험만 닫을 때는 한도를 내리지 않고 이 스위치를 끈다.
 *
 * 값은 예약과 조회마다 읽는다. 필드를 바꾸면 다음 요청부터 반영된다(테스트가 컨텍스트를 새로 만들지 않고 바꾼다).
 */
@ConfigurationProperties("manyak.guest-trial")
class GuestTrialProperties {
    /**
     * false면 게스트 체험 예약을 카운터와 새 기기 상한(A2)을 건드리지 않고 거절하고(호출부가 402), 체험 조회의 게스트 응답을 소진으로 준다.
     * 회원 체험, 가입 스냅샷은 그대로다. 되돌리면 그대로 남아 있던 기기 카운터로 이어진다.
     */
    var enabled: Boolean = true
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GuestTrialProperties::class)
class GuestTrialConfig
