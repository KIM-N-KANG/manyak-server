package com.knk.manyak.auth.event

import com.knk.manyak.auth.dto.SocialProvider
import org.springframework.context.ApplicationEventPublisher

/**
 * 탈퇴 직전에 Apple 활성 연동이 있던 회원의 Apple 토큰 철회 요청(KNK-2363, ACCOUNT 4-1-14).
 * [appleSubject]는 그 연동의 제공자 쪽 식별자(`sub`)로, 교환 응답의 `id_token`과 대조해 남의 코드를 거른다.
 * [storedRefreshToken]은 로그인 때 저장해 둔 갱신 토큰을 복호화한 값이다. 없거나 복호화에 실패하면 null이고
 * 그때는 [authorizationCode]를 교환한다. 코드와 토큰이 문자열로 찍히지 않게 data class로 두지 않는다.
 */
class AppleTokenRevocationRequested(
    val userPublicId: String,
    val authorizationCode: String?,
    val appleSubject: String,
    val storedRefreshToken: String? = null,
)

/**
 * Apple 갱신 토큰 저장 요청(KNK-2363, ACCOUNT 4-1-5). 소셜 인증 완료와 연동은 [authorizationCode]를 교환하고,
 * 동의 완료는 대기 전에 교환해 둔 [refreshTokenCiphertext]를 교환 없이 저장한다.
 * 코드와 암호문이 문자열로 찍히지 않게 data class로 두지 않는다.
 */
class AppleTokenStoreRequested(
    val userPublicId: String,
    val appleSubject: String,
    val authorizationCode: String?,
    val refreshTokenCiphertext: String? = null,
)

/** Apple이면서 코드나 암호문이 있을 때만 저장을 요청한다. 커밋 뒤(트랜잭션 밖이면 바로) 전용 실행기에서 처리된다. */
fun ApplicationEventPublisher.requestAppleTokenStore(
    provider: SocialProvider,
    userPublicId: String,
    providerUserId: String,
    authorizationCode: String?,
    refreshTokenCiphertext: String? = null,
) {
    if (provider != SocialProvider.APPLE || (authorizationCode.isNullOrBlank() && refreshTokenCiphertext == null)) return
    publishEvent(AppleTokenStoreRequested(userPublicId, providerUserId, authorizationCode, refreshTokenCiphertext))
}
