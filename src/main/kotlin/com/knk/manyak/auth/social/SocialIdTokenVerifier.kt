package com.knk.manyak.auth.social

import com.knk.manyak.auth.dto.SocialProvider
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/**
 * 소셜 provider가 발급한 ID 토큰을 검증하고 사용자 정보를 추출하는 포트.
 *
 * 구현은 토큰의 서명(provider JWK), issuer, audience(client-id), 만료를 검증한다.
 * 검증에 실패하면 401([org.springframework.web.server.ResponseStatusException])을 던진다.
 * 인스턴스는 provider별로 하나이며(검증 파라미터가 다르다), 배선은
 * [com.knk.manyak.auth.config.AuthConfig]가 provider → 검증기 맵으로 등록한다.
 * (SAM 인터페이스로 두어 테스트에서 가짜 구현을 람다로 주입할 수 있다.)
 */
fun interface SocialIdTokenVerifier {
    fun verify(idToken: String): SocialUserInfo

    /**
     * 요청의 원문 [nonce]와 함께 검증한다. Apple 검증기만 증명의 `nonce`를 대조하고 다른 제공자는 무시한다(ACCOUNT 4-1-1).
     * 기본 구현은 nonce를 쓰지 않는 제공자와 테스트용 가짜 검증기를 위한 것이다.
     */
    fun verify(idToken: String, nonce: String?): SocialUserInfo = verify(idToken)
}

/**
 * Apple 요청은 원문 `nonce`가 필수다. 없거나 비면 증명을 보기 전에 400으로 끊는다(ACCOUNT 4-2-2, 4-2-8, 4-2-9).
 * 다른 provider는 `nonce`를 보지 않는다.
 */
fun requireNonceFor(provider: SocialProvider, nonce: String?) {
    if (provider == SocialProvider.APPLE && nonce.isNullOrBlank()) {
        throw ResponseStatusException(HttpStatus.BAD_REQUEST, "nonce가 필요합니다.")
    }
}
