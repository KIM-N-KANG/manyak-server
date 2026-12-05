package com.knk.manyak.auth.social

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Apple 로그인 설정. `manyak.auth.apple` 프리픽스로 바인딩된다(KNK-2363, ACCOUNT 6-3).
 *
 * - [clientIds]: 허용할 client ID 목록(지금은 앱 번들 ID 하나). 비면 Apple 로그인, 재인증, 연동이 전부 거절된다.
 *   첫 값을 탈퇴 때 토큰 교환과 철회의 client ID로 쓴다.
 * - [teamId], [keyId], [privateKey]: 클라이언트 비밀 JWT 서명 키(`.p8`). 하나라도 비면 탈퇴 때 철회를 건너뛴다.
 *   로그인은 이 값들과 무관하다. 로그와 오류 보고에 남기지 않는다.
 */
@ConfigurationProperties(prefix = "manyak.auth.apple")
data class AppleAuthProperties(
    val clientIds: List<String> = emptyList(),
    val teamId: String = "",
    val keyId: String = "",
    val privateKey: String = "",
) {
    /** 철회에 필요한 값이 모두 있는지. 개인 키 형식은 여기서 보지 않는다(기동은 정상, 철회 때 실패로 기록). */
    val signingConfigured: Boolean
        get() = clientIds.isNotEmpty() && teamId.isNotBlank() && keyId.isNotBlank() && privateKey.isNotBlank()

    // 개인 키가 실수로 로그에 찍히지 않게 data class 기본 toString을 덮는다.
    override fun toString(): String = "AppleAuthProperties(clientIds=$clientIds, teamId=$teamId, keyId=$keyId, privateKey=***)"
}
