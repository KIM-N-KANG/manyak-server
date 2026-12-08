package com.knk.manyak.credit.config

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.util.Base64
import java.util.UUID

/** PAYMENT 5-5-10 "인앱 구매 키 형식", "알림 이력 미설정"과 조회 구간 설정(4-1-23). 키는 실행 중에 만든다. */
class AppStorePaymentPropertiesTests {
    private fun runner(vararg properties: String) = ApplicationContextRunner()
        .withBean(ObjectMapper::class.java, { JsonMapper() })
        .withUserConfiguration(AppStorePaymentConfig::class.java)
        .withPropertyValues(*properties)

    /** 머리줄을 조립해 비밀값 검사(gitleaks)가 테스트 문자열을 개인 키로 오인하지 않게 한다. */
    private fun pem(body: String) = "-----BEGIN " + "PRIVATE KEY-----\n$body\n-----END " + "PRIVATE KEY-----"

    @Test fun `형식이 잘못된 인앱 구매 키는 기동에 실패하고 메시지에 키 값이 없다`() {
        val malformed = pem("TUFOWUFLLU5PVC1BLUtFWQ==")
        runner("manyak.payment.app-store.api.private-key=$malformed").run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("MANYAK_APP_STORE_API_PRIVATE_KEY")
            var cause: Throwable? = context.startupFailure
            while (cause != null) {
                assertThat(cause.message.orEmpty()).doesNotContain("TUFOWUFLLU5PVC1BLUtFWQ")
                cause = cause.cause
            }
        }
    }

    @Test fun `PKCS8 EC 키는 PEM 원문과 줄바꿈 표기 모두 기동한다`() {
        val der = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair().private.encoded
        val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
        for (raw in listOf(pem(body), body.replace("\n", "\\n"))) {
            runner("manyak.payment.app-store.api.private-key=$raw").run { assertThat(it).hasNotFailed() }
        }
    }

    @Test fun `빈 키는 기동하고 키 셋과 번들 ID, 운영은 앱 Apple ID까지 있어야 알림 이력 대사가 켜진다`() {
        runner("manyak.payment.app-store.api.private-key=").run { assertThat(it).hasNotFailed() }
        fun properties(bundle: String = "app.ios", appleId: String = "123", keyId: String = "K", issuer: String = "I", key: String = "P") =
            AppStorePaymentProperties(bundleId = bundle, appAppleId = appleId, api = AppStorePaymentProperties.Api(keyId, issuer, key))

        for (dev in listOf(true, false)) {
            assertThat(properties().apiConfigured(dev)).isTrue()
            assertThat(properties(bundle = "").apiConfigured(dev)).isFalse()
            assertThat(properties(keyId = "").apiConfigured(dev)).isFalse()
            assertThat(properties(issuer = " ").apiConfigured(dev)).isFalse()
            assertThat(properties(key = "").apiConfigured(dev)).isFalse()
        }
        // 앱 Apple ID는 운영(dev 외 프로파일)에서만 필요하다.
        assertThat(properties(appleId = "").apiConfigured(devProfile = true)).isTrue()
        assertThat(properties(appleId = "").apiConfigured(devProfile = false)).isFalse()
    }

    @Test fun `알림 이력 조회 구간은 30일 미만이고 기본값은 29일, 주기는 1시간이다`() {
        for (lookback in listOf("30d", "0s")) {
            runner("manyak.payment.app-store.notification-history.lookback=$lookback").run { context ->
                assertThat(context).`as`(lookback).hasFailed()
                assertThat(context.startupFailure).hasStackTraceContaining("알림 이력 대사 조회 구간은 0일 초과 30일 미만이어야 합니다.")
            }
        }
        assertThat(AppStorePaymentProperties.NotificationHistory().lookback).isEqualTo(Duration.ofDays(29))
        assertThat(AppStorePaymentProperties.NotificationHistory().fixedDelay).isEqualTo(Duration.ofHours(1))
    }

    @Test fun `Sandbox 허용 회원 목록은 표준 소문자 UUID만 읽고 하나라도 아니면 목록 전체를 비활성으로 둔다`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        fun accounts(raw: String) = AppStorePaymentProperties(sandboxAccounts = raw).sandboxAccountIds

        assertThat(accounts("$first")).containsExactly(first)
        assertThat(accounts(" $first , $second ")).containsExactlyInAnyOrder(first, second)
        assertThat(AppStorePaymentProperties().sandboxAccountIds).isEmpty()
        for (invalid in listOf(
            "", "   ", "$first".uppercase(), "$first,not-a-uuid", "$first,,$second", "$first,", "${first}x", "1-1-1-1-1",
        )) {
            assertThat(accounts(invalid)).`as`(invalid).isEmpty()
        }
    }

    @Test fun `잘못된 Sandbox 허용 회원 목록도 기동은 정상이다`() {
        runner("manyak.payment.app-store.sandbox-accounts=not-a-uuid").run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context.getBean(AppStorePaymentProperties::class.java).sandboxAccountIds).isEmpty()
        }
    }
}
