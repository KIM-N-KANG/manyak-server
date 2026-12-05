package com.knk.manyak.auth.config

import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.global.observability.StructuredLogger
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** Apple 서명 키의 기동 동작(KNK-2363, ACCOUNT 6 "Apple 서명 키", 5-5-7 "철회 실행기"). */
class AppleSigningKeyStartupTests {
    private fun runner(privateKey: String, tokenEncryptionKey: String = "") = ApplicationContextRunner()
        .withUserConfiguration(AuthConfig::class.java)
        .withBean(JwtTokenProvider::class.java, { mock(JwtTokenProvider::class.java) })
        .withBean(StructuredLogger::class.java, { StructuredLogger() })
        .withPropertyValues(
            "manyak.auth.jwt.secret=test-only-jwt-secret-fixed-value-32-bytes-min",
            "manyak.auth.jwt.issuer=manyak-test",
            "manyak.auth.jwt.access-ttl=PT30M",
            "manyak.auth.jwt.refresh-ttl=P14D",
            "manyak.auth.apple.client-ids=app.manyak",
            "manyak.auth.apple.team-id=TEAM123456",
            "manyak.auth.apple.key-id=KEY1234567",
            "manyak.auth.apple.private-key=$privateKey",
            "manyak.auth.apple.token-encryption-key=$tokenEncryptionKey",
        )

    @Test
    fun `개인 키가 있는데 PKCS8 EC 키로 읽을 수 없으면 기동에 실패하고 오류에 키 값이 없다`() {
        val bad = "MIGTAgEAMBMGByqGSM49-not-a-real-key"
        runner(bad).run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("MANYAK_APPLE_PRIVATE_KEY")
            assertThat(generateSequence(context.startupFailure) { it.cause }.mapNotNull { it.message }.toList())
                .noneMatch { bad in it }
        }
    }

    @Test
    fun `개인 키가 비었거나 올바르면 기동한다`() {
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair().private
        for (value in listOf("", Base64.getEncoder().encodeToString(key.encoded))) {
            runner(value).run { context -> assertThat(context).hasNotFailed() }
        }
    }

    @Test
    fun `토큰 암호화 키가 있는데 32바이트 base64가 아니면 기동에 실패하고 오류에 키 값이 없다`() {
        val bad = Base64.getEncoder().encodeToString(ByteArray(31) { 3 })
        runner("", tokenEncryptionKey = bad).run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).hasStackTraceContaining("MANYAK_APPLE_TOKEN_ENCRYPTION_KEY")
            assertThat(generateSequence(context.startupFailure) { it.cause }.mapNotNull { it.message }.toList())
                .noneMatch { bad in it }
        }
        runner("", tokenEncryptionKey = Base64.getEncoder().encodeToString(ByteArray(32) { 3 })).run { context ->
            assertThat(context).hasNotFailed()
        }
    }
}
