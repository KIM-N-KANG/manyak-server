package com.knk.manyak.credit.appstore

import com.knk.manyak.credit.appstore.AppStoreTestPki.Chain
import com.knk.manyak.credit.config.AppStorePaymentConfig
import com.knk.manyak.credit.config.AppStorePaymentProperties
import com.knk.manyak.credit.config.appStoreSignedDataVerifier
import com.knk.manyak.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat

/**
 * 4-1-19 서명 검증과 5-1-4 App Store 거래와 서버 알림. 5-5-10의 서명, 서명 알고리즘과 사슬, "App Store 공식 검증기",
 * "App Store 폐기 확인 실패" 행을 검증기 단위로 고정한다. 공식 검증기에 테스트 루트를 넘기고 온라인 확인은 끈다.
 */
class AppStoreSignatureVerifierTests {
    private val properties = AppStorePaymentProperties(IntegrationTest.APP_STORE_BUNDLE_ID, IntegrationTest.APP_STORE_APP_APPLE_ID)
    private val verifier = verifier(onlineChecks = false)
    private val signedAt = Instant.parse("2026-12-05T01:00:00Z")
    private val payload = mapOf(
        "transactionId" to "2000000123456789", "signedDate" to signedAt.toEpochMilli(),
        "bundleId" to IntegrationTest.APP_STORE_BUNDLE_ID, "environment" to "Production",
    )

    @Test fun `내장 루트로 끝나는 사슬과 말단 키로 서명한 거래는 공식 검증기를 통과해 내용을 돌려준다`() {
        val verified = verifier.verifyTransaction(AppStoreTestPki.sign(payload))

        assertThat(verified.path("transactionId").asString()).isEqualTo("2000000123456789")
        assertThat(verified.path("signedDate").longValue()).isEqualTo(signedAt.toEpochMilli())
    }

    @Test fun `다른 번들과 허용하지 않는 환경, 운영 알림의 다른 앱 Apple ID는 서명이 맞으면 내용을 돌려주고 판정은 호출부가 한다`() {
        val otherBundle = verifier.verifyTransaction(AppStoreTestPki.sign(payload + ("bundleId" to "app.other.ios")))
        val sandbox = verifier.verifyTransaction(AppStoreTestPki.sign(payload + ("environment" to "Sandbox")))
        val otherApp = verifier.verifyNotification(AppStoreTestPki.sign(mapOf(
            "notificationType" to "TEST", "signedDate" to signedAt.toEpochMilli(),
            "data" to mapOf("bundleId" to IntegrationTest.APP_STORE_BUNDLE_ID, "environment" to "Production", "appAppleId" to 999L),
        )))

        assertThat(otherBundle.path("bundleId").asString()).isEqualTo("app.other.ios")
        assertThat(sandbox.path("environment").asString()).isEqualTo("Sandbox")
        assertThat(otherApp.path("data").path("appAppleId").longValue()).isEqualTo(999L)
    }

    @Test fun `다른 루트의 사슬, 내용이 바뀐 문자열, JWS 형식이 아닌 문자열은 거절한다`() {
        val signed = AppStoreTestPki.sign(payload)
        val (header, _, signature) = signed.split(".")
        val tampered = "$header.${AppStoreTestPki.sign(payload + ("transactionId" to "2000000999999999")).split(".")[1]}.$signature"

        for (jws in listOf(AppStoreTestPki.sign(payload, Chain.OTHER_ROOT), tampered, "not-a-jws", "", "a.b.c")) {
            assertThatThrownBy { verifier.verifyTransaction(jws) }.isInstanceOf(AppStoreVerificationException::class.java)
            assertThatThrownBy { verifier.verifyNotification(jws) }.isInstanceOf(AppStoreVerificationException::class.java)
        }
    }

    @Test fun `ES256이 아닌 알고리즘과 3개가 아닌 사슬, 서명 시각에 만료된 말단, App Store 확장이 없는 말단은 거절한다`() {
        val rejected = listOf(
            AppStoreTestPki.signWithAlgorithm("none", payload),
            AppStoreTestPki.signWithAlgorithm("HS256", payload),
            AppStoreTestPki.sign(payload, certificates = 2),
            AppStoreTestPki.sign(payload, Chain.EXPIRED_LEAF),
            AppStoreTestPki.sign(payload, Chain.NO_EXTENSION),
        )
        for (jws in rejected) {
            assertThatThrownBy { verifier.verifyTransaction(jws) }.isInstanceOf(AppStoreVerificationException::class.java)
        }
    }

    @Test fun `온라인 확인을 끄면 인증서 유효기간은 서명 시각 기준이고 서명 시각이 없는 내용은 거절한다`() {
        val signedWhileValid = payload + ("signedDate" to Instant.parse("2020-06-01T00:00:00Z").toEpochMilli())

        assertThat(verifier.verifyTransaction(AppStoreTestPki.sign(signedWhileValid, Chain.EXPIRED_LEAF)).path("transactionId").asString())
            .isEqualTo("2000000123456789")
        assertThatThrownBy { verifier.verifyTransaction(AppStoreTestPki.sign(payload - "signedDate")) }
            .isInstanceOf(AppStoreVerificationException::class.java)
    }

    @Test fun `폐기 여부를 확인하지 못하면 서명 불일치와 다른 다시 시도할 수 있는 실패다`() {
        // 닫힌 포트의 OCSP 주소를 가진 사슬이다. 온라인 확인을 켜면 Apple OCSP 응답 없음과 같은 폐기 상태 미정이 된다.
        val online = verifier(onlineChecks = true)
        val unreachable = AppStoreTestPki.sign(payload, Chain.UNREACHABLE_OCSP)

        assertThat(verifier.verifyTransaction(unreachable).path("transactionId").asString()).isEqualTo("2000000123456789")
        assertThatThrownBy { online.verifyTransaction(unreachable) }
            .isInstanceOf(AppStoreRevocationUncheckedException::class.java).hasNoCause()
        assertThatThrownBy { online.verifyNotification(unreachable) }
            .isInstanceOf(AppStoreRevocationUncheckedException::class.java)
        // OCSP 주소가 없는 사슬은 폐기 상태 미정이 아니라 사슬 실패다.
        assertThatThrownBy { online.verifyTransaction(AppStoreTestPki.sign(payload)) }
            .isInstanceOf(AppStoreVerificationException::class.java)
        assertThatThrownBy { online.verifyTransaction(AppStoreTestPki.sign(payload, Chain.OTHER_ROOT)) }
            .isInstanceOf(AppStoreVerificationException::class.java)
    }

    @Test fun `검증 실패 예외는 원인과 입력을 담지 않는다`() {
        val exception = runCatching { verifier.verifyTransaction(AppStoreTestPki.sign(payload, Chain.OTHER_ROOT)) }.exceptionOrNull()!!

        assertThat(exception.cause).isNull()
        assertThat(exception.message).isEqualTo("App Store 서명 검증 실패")
    }

    @Test fun `운영 루트는 Apple 배포처의 AppleRootCA-G3이다`() {
        val root = AppStorePaymentConfig().appleRootCertificate()

        assertThat(root.subjectX500Principal.name).contains("CN=Apple Root CA - G3")
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(root.encoded)))
            .isEqualTo("63343abfb89a6a03ebb57e9b3f5fa7be7c4f5c756f3017b3a8c488c3653e9179")
    }

    private fun verifier(onlineChecks: Boolean) = AppStoreSignatureVerifier(
        appStoreSignedDataVerifier(AppStoreTestPki.root, properties, sandbox = false, onlineChecks = onlineChecks),
        JsonMapper.builder().build(),
    )
}
