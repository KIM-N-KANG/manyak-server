package com.knk.manyak.credit.google

import org.springframework.core.convert.converter.Converter
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtClaimNames
import org.springframework.security.oauth2.jwt.JwtException
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.MappedJwtClaimSetConverter
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder

/**
 * Google Play 실시간 알림(Pub/Sub 푸시)의 OIDC 토큰 검증(PAYMENT 5-1-4).
 * 서명은 [decoder]가 RS256만 받아 검증하고, 만료, 발급자, 대상, 푸시 서비스 계정, `email_verified`를 확인한다.
 * 운영은 Google 공개 키 주소의 디코더를, 테스트는 자체 공개 키 디코더를 주입한다.
 */
class GooglePlayNotificationVerifier(
    private val audience: String,
    private val serviceAccountEmail: String,
    private val decoder: NimbusJwtDecoder,
) {
    init {
        // 기본 변환은 iss를 URL로 바꾸려다 스킴 없는 "accounts.google.com"에서 실패한다. 문자열로 둔다.
        decoder.setClaimSetConverter(MappedJwtClaimSetConverter.withDefaults(mapOf(JwtClaimNames.ISS to Converter<Any, Any> { it.toString() })))
        decoder.setJwtValidator(DelegatingOAuth2TokenValidator(JwtValidators.createDefault(), OAuth2TokenValidator(::validate)))
    }

    /** 토큰이 통과하면 true. 공개 키를 받지 못한 경우를 포함해 모든 실패는 false다. */
    fun verify(token: String): Boolean = try {
        decoder.decode(token)
        true
    } catch (_: JwtException) {
        false
    }

    private fun validate(jwt: Jwt): OAuth2TokenValidatorResult =
        if (jwt.getClaimAsString(JwtClaimNames.ISS) in ISSUERS && audience.isNotBlank() && audience in jwt.audience.orEmpty() &&
            serviceAccountEmail.isNotBlank() && jwt.getClaimAsString("email") == serviceAccountEmail &&
            jwt.getClaimAsBoolean("email_verified") == true
        ) {
            OAuth2TokenValidatorResult.success()
        } else {
            OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token"))
        }

    companion object {
        const val GOOGLE_JWK_SET_URI = "https://www.googleapis.com/oauth2/v3/certs"
        private val ISSUERS = setOf("accounts.google.com", "https://accounts.google.com")
    }
}
