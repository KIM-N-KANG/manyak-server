package com.knk.manyak.credit.config

import com.google.auth.oauth2.GoogleCredentials
import com.knk.manyak.credit.google.GooglePlayClient
import com.knk.manyak.credit.google.GooglePlayNotificationVerifier
import com.knk.manyak.credit.google.GooglePlayUnavailableException
import com.knk.manyak.credit.google.RestGooglePlayClient
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestTemplate
import java.time.Duration
import java.util.UUID

@ConfigurationProperties("manyak.payment.google-play")
class GooglePlayPaymentProperties(
    val serviceAccountJson: String = "",
    val packageName: String = "",
    val voidedReconcile: VoidedReconcile = VoidedReconcile(),
    val rtdn: Rtdn = Rtdn(),
    /** 운영(dev 외 프로파일)에서 본인의 라이선스 테스트 구매를 적립할 회원 공개 식별자. 콤마 구분(5-1-4, 6-3). 로그에 남기지 않는다. */
    val testAccounts: String = "",
) {
    /** 서비스 계정 키와 패키지 이름이 모두 있어야 결제와 무효 구매 대사가 동작한다(6-1). */
    val configured: Boolean get() = serviceAccountJson.isNotBlank() && packageName.isNotBlank()

    /** 테스트 구매 허용 회원. 형식은 App Store Sandbox 허용 회원 목록과 같다([parseTestPurchaseAccounts]). */
    val testAccountIds: Set<UUID> = parseTestPurchaseAccounts(testAccounts)

    /** 값은 있지만 형식 때문에 목록 전체를 버렸다. */
    val testAccountsInvalid: Boolean get() = testAccounts.isNotBlank() && testAccountIds.isEmpty()

    /** 결제 설정에 더해 OIDC 대상과 푸시 서비스 계정이 모두 있어야 실시간 알림을 처리한다(6-3). */
    val rtdnConfigured: Boolean get() = configured && rtdn.audience.isNotBlank() && rtdn.serviceAccountEmail.isNotBlank()

    /** 실시간 개발자 알림의 Pub/Sub 푸시 구독 설정. [audience]는 구독의 OIDC 대상, [serviceAccountEmail]은 토큰을 서명하는 서비스 계정이다. */
    class Rtdn(val audience: String = "", val serviceAccountEmail: String = "")

    class VoidedReconcile(
        val fixedDelay: Duration = Duration.ofHours(1),
        val lookback: Duration = Duration.ofDays(29),
    ) {
        init {
            require(!fixedDelay.isZero && !fixedDelay.isNegative) { "무효 구매 대사 주기는 양수여야 합니다." }
            require(!lookback.isZero && !lookback.isNegative && lookback < Duration.ofDays(30)) {
                "무효 구매 대사 조회 구간은 0일 초과 30일 미만이어야 합니다."
            }
        }
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GooglePlayPaymentProperties::class)
class GooglePlayPaymentConfig {
    /** Google 공개 키는 첫 검증 때 받아 캐시한다. 받지 못하면 검증 실패(401)이고 Pub/Sub이 다시 보낸다(6-4). */
    @Bean
    fun googlePlayNotificationVerifier(properties: GooglePlayPaymentProperties): GooglePlayNotificationVerifier {
        val keys = RestTemplate(SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(Duration.ofSeconds(5))
            setReadTimeout(Duration.ofSeconds(10))
        })
        val decoder = NimbusJwtDecoder.withJwkSetUri(GooglePlayNotificationVerifier.GOOGLE_JWK_SET_URI)
            .jwsAlgorithm(SignatureAlgorithm.RS256).restOperations(keys).build()
        return GooglePlayNotificationVerifier(properties.rtdn.audience, properties.rtdn.serviceAccountEmail, decoder)
    }

    @Bean
    fun googlePlayClient(properties: GooglePlayPaymentProperties): GooglePlayClient {
        // 빈 값은 미설정으로 기동한다. 값이 있으면 기동 때 해석해 키 오류를 배포 시점에 드러낸다.
        val credentials = properties.serviceAccountJson.takeIf { it.isNotBlank() }?.let {
            try {
                GoogleCredentials.fromStream(it.byteInputStream()).createScoped("https://www.googleapis.com/auth/androidpublisher")
            } catch (_: Exception) {
                // 파서 예외에 키 일부가 섞일 수 있어 원인을 기동 로그에 남기지 않는다.
                throw IllegalArgumentException("Google Play 서비스 계정 JSON이 올바르지 않습니다.")
            }
        }
        val rest = RestClient.builder().baseUrl("https://androidpublisher.googleapis.com")
            .requestFactory(SimpleClientHttpRequestFactory().apply {
                setConnectTimeout(Duration.ofSeconds(5))
                setReadTimeout(Duration.ofSeconds(10))
            }).build()
        return RestGooglePlayClient(rest) {
            val configured = credentials ?: throw GooglePlayUnavailableException()
            configured.refreshIfExpired()
            configured.accessToken.tokenValue
        }
    }
}
