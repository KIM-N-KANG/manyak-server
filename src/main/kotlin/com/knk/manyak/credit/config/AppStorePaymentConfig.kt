package com.knk.manyak.credit.config

import com.apple.itunes.storekit.model.Environment as AppleEnvironment
import com.apple.itunes.storekit.verification.SignedDataVerifier
import com.knk.manyak.credit.appstore.AppStoreServerApiClient
import com.knk.manyak.credit.appstore.AppStoreSignatureVerifier
import com.knk.manyak.credit.appstore.parseAppStorePrivateKey
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import tools.jackson.databind.ObjectMapper
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.UUID

@ConfigurationProperties("manyak.payment.app-store")
class AppStorePaymentProperties(
    val bundleId: String = "",
    /** App Store Connect의 앱 Apple ID. 운영 환경(`Production`) 서버 알림의 `data.appAppleId`와 대조한다. */
    val appAppleId: String = "",
    val api: Api = Api(),
    val notificationHistory: NotificationHistory = NotificationHistory(),
    /** 운영(dev 외 프로파일)에서 본인의 Sandbox 거래를 적립할 회원 공개 식별자. 콤마 구분(5-1-4, 6-3). 로그에 남기지 않는다. */
    val sandboxAccounts: String = "",
) {
    /** 번들 ID가 있어야 구매 적립과 서버 알림이 동작한다(6-3). */
    val configured: Boolean get() = bundleId.isNotBlank()

    /** Sandbox 허용 회원. 비었거나 표준 소문자 UUID가 아닌 값이 하나라도 있으면 빈 집합(운영 Sandbox 모두 거절)이고 기동은 정상이다. */
    val sandboxAccountIds: Set<UUID> = parseSandboxAccounts(sandboxAccounts)

    /** 값은 있지만 형식 때문에 목록 전체를 버렸다. */
    val sandboxAccountsInvalid: Boolean get() = sandboxAccounts.isNotBlank() && sandboxAccountIds.isEmpty()

    /**
     * 번들 ID와 인앱 구매 키 셋이 모두 있어야 App Store Server API를 호출하고 알림 이력 대사를 실행한다(4-1-23, 6-4).
     * 운영(dev 외 프로파일)은 앱 Apple ID도 있어야 한다. 없으면 이력의 운영 알림이 모두 무시돼 대사가 아무것도 메우지 못한다.
     */
    fun apiConfigured(devProfile: Boolean): Boolean =
        configured && api.keyId.isNotBlank() && api.issuerId.isNotBlank() && api.privateKey.isNotBlank() &&
            (devProfile || appAppleId.isNotBlank())

    /** App Store Connect에서 발급한 인앱 구매 키. [privateKey]는 PEM 원문이고 저장소와 로그에 남기지 않는다(5-1-4). */
    class Api(val keyId: String = "", val issuerId: String = "", val privateKey: String = "") {
        override fun toString(): String = "Api(keyId=$keyId, issuerId=$issuerId, privateKey=***)"
    }

    class NotificationHistory(
        val fixedDelay: Duration = Duration.ofHours(1),
        val lookback: Duration = Duration.ofDays(29),
    ) {
        init {
            require(!fixedDelay.isZero && !fixedDelay.isNegative) { "알림 이력 대사 주기는 양수여야 합니다." }
            require(!lookback.isZero && !lookback.isNegative && lookback < Duration.ofDays(30)) {
                "알림 이력 대사 조회 구간은 0일 초과 30일 미만이어야 합니다."
            }
        }
    }
}

private fun parseSandboxAccounts(raw: String): Set<UUID> {
    if (raw.isBlank()) return emptySet()
    val ids = raw.split(",").map { token ->
        val value = token.trim()
        runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString() == value } ?: return emptySet()
    }
    return ids.toSet()
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AppStorePaymentProperties::class)
class AppStorePaymentConfig {
    /**
     * 주소는 프로파일 고정값이다. 개발(dev)은 Sandbox, 그 밖은 운영(4-1-23).
     * 빈 키는 미설정으로 기동하고, 형식이 잘못된 키는 기동에 실패한다(6-4).
     */
    @Bean
    fun appStoreServerApiClient(properties: AppStorePaymentProperties, environment: Environment) = AppStoreServerApiClient(
        properties.api.privateKey.takeIf { it.isNotBlank() }?.let(::parseAppStorePrivateKey),
        properties.api.keyId, properties.api.issuerId, properties.bundleId, sandbox = environment.matchesProfiles("dev"),
    )

    /** 운영 검증기는 내장한 Apple 루트를 신뢰하고 Apple OCSP로 인증서 폐기를 온라인 확인한다(5-1-4). */
    @Bean
    fun appStoreSignatureVerifier(properties: AppStorePaymentProperties, environment: Environment, mapper: ObjectMapper) =
        AppStoreSignatureVerifier(
            appStoreSignedDataVerifier(appleRootCertificate(), properties, sandbox = environment.matchesProfiles("dev"), onlineChecks = true),
            mapper,
        )

    /** https://www.apple.com/certificateauthority/AppleRootCA-G3.cer 원본. SHA-256 63343abf…653e9179. */
    fun appleRootCertificate(): X509Certificate =
        checkNotNull(javaClass.getResourceAsStream("/appstore/AppleRootCA-G3.cer")) { "Apple 루트 인증서가 없습니다." }
            .use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
}

/**
 * Apple 공식 서명 검증기. 번들 ID, 앱 Apple ID, 환경(dev는 Sandbox, 그 밖은 운영)을 넘긴다.
 * 이 값들의 불일치는 [AppStoreSignatureVerifier]가 기존 판정 규칙에 넘긴다. 라이브러리는 운영 환경이면 앱 Apple ID를 요구하므로,
 * 비어 있거나 숫자가 아니면 0을 넘긴다. 그 경우 운영 서버 알림은 미설정 503이거나 앱 Apple ID 불일치로 무시된다.
 */
fun appStoreSignedDataVerifier(
    root: X509Certificate, properties: AppStorePaymentProperties, sandbox: Boolean, onlineChecks: Boolean,
) = SignedDataVerifier(
    setOf(root.encoded.inputStream()), properties.bundleId, properties.appAppleId.toLongOrNull() ?: 0L,
    if (sandbox) AppleEnvironment.SANDBOX else AppleEnvironment.PRODUCTION, onlineChecks,
)
