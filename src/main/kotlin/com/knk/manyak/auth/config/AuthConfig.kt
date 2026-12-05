package com.knk.manyak.auth.config

import com.knk.manyak.auth.dto.SocialProvider
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.social.AppleAuthProperties
import com.knk.manyak.auth.social.AppleTokenCipher
import com.knk.manyak.auth.social.AppleTokenRevoker
import com.knk.manyak.global.observability.MdcTaskDecorator
import com.knk.manyak.global.observability.StructuredLogger
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import java.util.concurrent.Executor
import com.knk.manyak.auth.social.GoogleAuthProperties
import com.knk.manyak.auth.social.KakaoAuthProperties
import com.knk.manyak.auth.social.NimbusSocialIdTokenVerifier
import com.knk.manyak.auth.social.SocialIdTokenVerifier
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.oauth2.jwt.JwtDecoder

/**
 * 인증 설정 바인딩과 JWT 검증·소셜 ID 토큰 검증 빈을 등록한다.
 *
 * - [AuthProperties](`manyak.auth.jwt`)·[GoogleAuthProperties](`manyak.auth.google`)·
 *   [KakaoAuthProperties](`manyak.auth.kakao`)·[AppleAuthProperties](`manyak.auth.apple`)를 활성화(@EnableConfigurationProperties)한다.
 * - 리소스 서버가 Bearer 토큰을 검증할 때 쓰는 [JwtDecoder]를 [JwtTokenProvider](발급과 같은 secret)로 노출한다.
 * - 소셜 검증기는 provider별로 한 개씩 만들어 [socialIdTokenVerifiers] 맵으로 묶는다. 검증 파라미터(JWK Set URI·issuer)는
 *   스펙 §4-5 표의 고정값이며, discovery 문서를 런타임에 조회하지 않는다(외부 의존 추가 없음).
 */
@Configuration
@EnableConfigurationProperties(
    AuthProperties::class,
    AdminTokenProperties::class,
    GoogleAuthProperties::class,
    KakaoAuthProperties::class,
    AppleAuthProperties::class,
)
class AuthConfig {

    @Bean
    fun jwtDecoder(jwtTokenProvider: JwtTokenProvider): JwtDecoder = jwtTokenProvider.jwtDecoder()

    @Bean
    fun googleIdTokenVerifier(properties: GoogleAuthProperties): SocialIdTokenVerifier =
        NimbusSocialIdTokenVerifier(
            SocialProvider.GOOGLE,
            GOOGLE_JWK_SET_URI,
            GOOGLE_ISSUERS,
            properties.clientIds,
        )

    @Bean
    fun kakaoIdTokenVerifier(properties: KakaoAuthProperties): SocialIdTokenVerifier =
        NimbusSocialIdTokenVerifier(
            SocialProvider.KAKAO,
            KAKAO_JWK_SET_URI,
            KAKAO_ISSUERS,
            properties.clientIds,
        )

    @Bean
    fun appleIdTokenVerifier(properties: AppleAuthProperties): SocialIdTokenVerifier =
        NimbusSocialIdTokenVerifier(
            SocialProvider.APPLE,
            APPLE_JWK_SET_URI,
            APPLE_ISSUERS,
            properties.clientIds,
        )

    /** 개인 키가 있는데 형식이 틀리면 여기서 기동이 실패한다(ACCOUNT 6). */
    @Bean
    fun appleTokenRevoker(properties: AppleAuthProperties, logger: StructuredLogger): AppleTokenRevoker =
        AppleTokenRevoker(properties, logger)

    /** 토큰 암호화 키가 있는데 형식이 틀리면 여기서 기동이 실패한다(ACCOUNT 6). */
    @Bean
    fun appleTokenCipher(properties: AppleAuthProperties): AppleTokenCipher = AppleTokenCipher(properties.tokenEncryptionKey)

    /**
     * Apple 토큰 저장과 철회 전용 실행기(ACCOUNT 5-3-5). 다른 비동기 작업과 나누고 스레드 2개, 대기열 100건으로 묶는다.
     * 대기열이 차면 거절하고 리스너가 `queue_full`로 남긴다.
     */
    @Bean(name = [APPLE_REVOCATION_EXECUTOR])
    fun appleRevocationExecutor(): Executor =
        ThreadPoolTaskExecutor().apply {
            corePoolSize = 2
            maxPoolSize = 2
            queueCapacity = 100
            setThreadNamePrefix("apple-revoke-")
            setTaskDecorator(MdcTaskDecorator())
            initialize()
        }

    /**
     * provider → 검증기. 항목이 없는 provider(NAVER는 enum에만 예약)는 로그인이 열리지 않는다(fail-closed).
     * 로그인 서비스가 이 맵으로만 검증기를 찾으므로, 새 provider 추가는 여기에 항목을 더하는 일이 된다.
     */
    @Bean
    fun socialIdTokenVerifiers(
        @Qualifier("googleIdTokenVerifier") google: SocialIdTokenVerifier,
        @Qualifier("kakaoIdTokenVerifier") kakao: SocialIdTokenVerifier,
        @Qualifier("appleIdTokenVerifier") apple: SocialIdTokenVerifier,
    ): Map<SocialProvider, SocialIdTokenVerifier> = mapOf(
        SocialProvider.GOOGLE to google,
        SocialProvider.KAKAO to kakao,
        SocialProvider.APPLE to apple,
    )

    companion object {
        // 스펙 §4-5 검증 파라미터 표. 값 오타는 해당 provider 로그인 전면 실패로 이어지므로 테스트가 리터럴로 고정한다.
        const val GOOGLE_JWK_SET_URI = "https://www.googleapis.com/oauth2/v3/certs"

        /** Google은 iss를 https 유무 두 형식으로 발급한다. */
        val GOOGLE_ISSUERS = setOf("https://accounts.google.com", "accounts.google.com")

        const val KAKAO_JWK_SET_URI = "https://kauth.kakao.com/.well-known/jwks.json"
        val KAKAO_ISSUERS = setOf("https://kauth.kakao.com")

        const val APPLE_REVOCATION_EXECUTOR = "appleRevocationExecutor"

        const val APPLE_JWK_SET_URI = "https://appleid.apple.com/auth/keys"
        val APPLE_ISSUERS = setOf("https://appleid.apple.com")
    }
}
