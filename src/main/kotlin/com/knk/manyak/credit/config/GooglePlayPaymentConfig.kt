package com.knk.manyak.credit.config

import com.google.auth.oauth2.GoogleCredentials
import com.knk.manyak.credit.google.GooglePlayClient
import com.knk.manyak.credit.google.GooglePlayUnavailableException
import com.knk.manyak.credit.google.RestGooglePlayClient
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.RestClient
import java.time.Duration

@ConfigurationProperties("manyak.payment.google-play")
class GooglePlayPaymentProperties(
    val serviceAccountJson: String = "",
    val packageName: String = "",
    val voidedReconcile: VoidedReconcile = VoidedReconcile(),
) {
    /** 서비스 계정 키와 패키지 이름이 모두 있어야 결제와 무효 구매 대사가 동작한다(6-1). */
    val configured: Boolean get() = serviceAccountJson.isNotBlank() && packageName.isNotBlank()

    class VoidedReconcile(
        val fixedDelay: Duration = Duration.ofHours(1),
        val lookback: Duration = Duration.ofDays(30),
    ) {
        init {
            require(!fixedDelay.isZero && !fixedDelay.isNegative) { "무효 구매 대사 주기는 양수여야 합니다." }
            require(!lookback.isZero && !lookback.isNegative && lookback <= Duration.ofDays(30)) {
                "무효 구매 대사 조회 구간은 0일 초과 30일 이하여야 합니다."
            }
        }
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GooglePlayPaymentProperties::class)
class GooglePlayPaymentConfig {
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
