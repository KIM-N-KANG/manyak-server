package com.knk.manyak.credit.config

import com.knk.manyak.credit.appstore.AppStoreSignatureVerifier
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.ObjectMapper
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

@ConfigurationProperties("manyak.payment.app-store")
class AppStorePaymentProperties(
    val bundleId: String = "",
    /** App Store Connect의 앱 Apple ID. 운영 환경(`Production`) 서버 알림의 `data.appAppleId`와 대조한다. */
    val appAppleId: String = "",
) {
    /** 번들 ID가 있어야 구매 적립과 서버 알림이 동작한다(6-3). */
    val configured: Boolean get() = bundleId.isNotBlank()
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AppStorePaymentProperties::class)
class AppStorePaymentConfig {
    @Bean
    fun appStoreSignatureVerifier(mapper: ObjectMapper) = AppStoreSignatureVerifier(appleRootCertificate(), mapper)

    /** https://www.apple.com/certificateauthority/AppleRootCA-G3.cer 원본. SHA-256 63343abf…653e9179. */
    fun appleRootCertificate(): X509Certificate =
        checkNotNull(javaClass.getResourceAsStream("/appstore/AppleRootCA-G3.cer")) { "Apple 루트 인증서가 없습니다." }
            .use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
}
