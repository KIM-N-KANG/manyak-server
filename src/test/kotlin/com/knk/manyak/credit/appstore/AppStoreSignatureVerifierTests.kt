package com.knk.manyak.credit.appstore

import com.knk.manyak.credit.appstore.AppStoreTestPki.Chain
import com.knk.manyak.credit.config.AppStorePaymentConfig
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat

/** 4-1-19 서명 검증과 5-1-4 App Store 거래와 서버 알림. 5-5-10의 서명, 서명 알고리즘과 사슬 행을 검증기 단위로 고정한다. */
class AppStoreSignatureVerifierTests {
    private val verifier = AppStoreSignatureVerifier(AppStoreTestPki.root, JsonMapper.builder().build())
    private val signedAt = Instant.parse("2026-12-05T01:00:00Z")
    private val payload = mapOf("transactionId" to "2000000123456789", "signedDate" to signedAt.toEpochMilli())

    @Test fun `내장 루트로 끝나는 사슬과 말단 키로 서명한 거래는 검증 뒤 내용을 돌려준다`() {
        val verified = verifier.verify(AppStoreTestPki.sign(payload))

        assertThat(verified.path("transactionId").asString()).isEqualTo("2000000123456789")
        assertThat(verified.path("signedDate").longValue()).isEqualTo(signedAt.toEpochMilli())
    }

    @Test fun `다른 루트의 사슬, 내용이 바뀐 문자열, JWS 형식이 아닌 문자열은 거절한다`() {
        val signed = AppStoreTestPki.sign(payload)
        val (header, _, signature) = signed.split(".")
        val tampered = "$header.${AppStoreTestPki.sign(payload + ("transactionId" to "2000000999999999")).split(".")[1]}.$signature"

        for (jws in listOf(AppStoreTestPki.sign(payload, Chain.OTHER_ROOT), tampered, "not-a-jws", "", "a.b.c")) {
            assertThatThrownBy { verifier.verify(jws) }.isInstanceOf(AppStoreVerificationException::class.java)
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
            assertThatThrownBy { verifier.verify(jws) }.isInstanceOf(AppStoreVerificationException::class.java)
        }
    }

    @Test fun `인증서 유효기간은 현재 시각이 아니라 서명 시각 기준이다`() {
        val signedWhileValid = payload + ("signedDate" to Instant.parse("2020-06-01T00:00:00Z").toEpochMilli())

        assertThat(verifier.verify(AppStoreTestPki.sign(signedWhileValid, Chain.EXPIRED_LEAF)).path("transactionId").asString())
            .isEqualTo("2000000123456789")
        assertThatThrownBy { verifier.verify(AppStoreTestPki.sign(mapOf("transactionId" to "1"))) }
            .isInstanceOf(AppStoreVerificationException::class.java)
    }

    @Test fun `검증 실패 예외는 원인과 입력을 담지 않는다`() {
        val exception = runCatching { verifier.verify(AppStoreTestPki.sign(payload, Chain.OTHER_ROOT)) }.exceptionOrNull()!!

        assertThat(exception.cause).isNull()
        assertThat(exception.message).isEqualTo("App Store 서명 검증 실패")
    }

    @Test fun `운영 루트는 Apple 배포처의 AppleRootCA-G3이다`() {
        val root = AppStorePaymentConfig().appleRootCertificate()

        assertThat(root.subjectX500Principal.name).contains("CN=Apple Root CA - G3")
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(root.encoded)))
            .isEqualTo("63343abfb89a6a03ebb57e9b3f5fa7be7c4f5c756f3017b3a8c488c3653e9179")
    }
}
