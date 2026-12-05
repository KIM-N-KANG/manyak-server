package com.knk.manyak.auth.social

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.Base64

/** Apple 갱신 토큰 암호문(KNK-2363, ACCOUNT 5-1-4 "Apple 갱신 토큰", 5-5-7 "토큰 암호문"). */
class AppleTokenCipherTests {
    private fun key(seed: Int) = Base64.getEncoder().encodeToString(ByteArray(32) { (it + seed).toByte() })
    private val cipher = AppleTokenCipher(key(1))

    @Test
    fun `같은 토큰을 두 번 저장하면 IV가 달라 암호문이 다르고 둘 다 복호화된다`() {
        val first = cipher.encrypt("apple-refresh-token")
        val second = cipher.encrypt("apple-refresh-token")

        assertThat(first).isNotEqualTo(second).startsWith("v1:").doesNotContain("apple-refresh-token")
        // v1: 뒤는 base64(12바이트 IV + 암호문 + 16바이트 태그)다.
        assertThat(Base64.getDecoder().decode(first.removePrefix("v1:"))).hasSize(12 + "apple-refresh-token".length + 16)
        assertThat(cipher.decrypt(first)).isEqualTo("apple-refresh-token")
        assertThat(cipher.decrypt(second)).isEqualTo("apple-refresh-token")
    }

    @Test
    fun `다른 키, 변조된 암호문, 모르는 형식은 복호화에 실패한다`() {
        val stored = cipher.encrypt("apple-refresh-token")
        val bytes = Base64.getDecoder().decode(stored.removePrefix("v1:")).also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }

        assertThat(AppleTokenCipher(key(2)).decrypt(stored)).isNull()
        assertThat(cipher.decrypt("v1:" + Base64.getEncoder().encodeToString(bytes))).isNull()
        assertThat(cipher.decrypt("v2:" + stored.removePrefix("v1:"))).isNull()
        assertThat(cipher.decrypt("v1:not-base64!")).isNull()
        assertThat(cipher.decrypt("v1:")).isNull()
    }

    @Test
    fun `키가 비면 꺼지고 복호화는 null이다`() {
        val disabled = AppleTokenCipher("")

        assertThat(disabled.enabled).isFalse()
        assertThat(disabled.decrypt(cipher.encrypt("apple-refresh-token"))).isNull()
        assertThat(cipher.enabled).isTrue()
    }

    @Test
    fun `키가 base64가 아니거나 32바이트가 아니면 만들 때 실패하고 메시지에 키 값이 없다`() {
        val short = Base64.getEncoder().encodeToString(ByteArray(16) { 7 })
        for (bad in listOf("not base64 key!!", short)) {
            assertThatThrownBy { AppleTokenCipher(bad) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("MANYAK_APPLE_TOKEN_ENCRYPTION_KEY")
                .hasMessageNotContaining(bad)
                .hasNoCause()
        }
        assertThat(cipher.toString()).isEqualTo("AppleTokenCipher(enabled=true)")
    }
}
