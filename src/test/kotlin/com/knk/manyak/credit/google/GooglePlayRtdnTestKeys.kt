package com.knk.manyak.credit.google

import com.knk.manyak.credit.config.GooglePlayPaymentProperties
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Date

/**
 * Google Play 실시간 알림의 OIDC 토큰(PAYMENT 5-5-10). 개인 키를 저장소에 두지 않으려고 실행 중에 RSA 키를 만든다.
 * 검증기는 [key]의 공개 키를 신뢰하고, [token]은 기본값으로 통과하는 토큰을 만든다.
 */
object GooglePlayRtdnTestKeys {
    const val AUDIENCE = "https://test.manyak.app/api/v1/webhooks/google-play"
    const val SERVICE_ACCOUNT = "rtdn-push@manyak-test.iam.gserviceaccount.com"

    val key: KeyPair = rsa()
    val otherKey: KeyPair = rsa()

    fun token(
        issuer: String = "https://accounts.google.com",
        audience: String = AUDIENCE,
        email: String = SERVICE_ACCOUNT,
        emailVerified: Boolean = true,
        expiresAt: Instant = Instant.now().plusSeconds(600),
        signingKey: KeyPair = key,
        algorithm: JWSAlgorithm = JWSAlgorithm.RS256,
    ): String = SignedJWT(
        JWSHeader.Builder(algorithm).keyID("test-key").build(),
        JWTClaimsSet.Builder().issuer(issuer).audience(audience).subject("1234567890")
            .claim("email", email).claim("email_verified", emailVerified)
            .issueTime(Date.from(expiresAt.minusSeconds(3600))).expirationTime(Date.from(expiresAt)).build(),
    ).apply { sign(RSASSASigner(signingKey.private)) }.serialize()

    private fun rsa() = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
}

/** 통합 테스트의 검증기는 [GooglePlayRtdnTestKeys.key]를 신뢰한다. 운영 검증기 빈은 그대로 두고 이 빈이 우선한다. */
@TestConfiguration(proxyBeanMethods = false)
class GooglePlayRtdnTestKeyConfig {
    @Bean
    @Primary
    fun testGooglePlayNotificationVerifier(properties: GooglePlayPaymentProperties) = GooglePlayNotificationVerifier(
        properties.rtdn.audience, properties.rtdn.serviceAccountEmail,
        NimbusJwtDecoder.withPublicKey(GooglePlayRtdnTestKeys.key.public as RSAPublicKey).build(),
    )
}
