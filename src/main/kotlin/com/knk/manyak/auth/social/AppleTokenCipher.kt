package com.knk.manyak.auth.social

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Apple 갱신 토큰 암호화(KNK-2363, ACCOUNT 5-1-4 "Apple 갱신 토큰").
 *
 * AES-256-GCM, 행마다 새 12바이트 IV. 저장 형식은 `v1:` + base64(IV‖암호문‖태그)다. 키는 DB에 두지 않고
 * `MANYAK_APPLE_TOKEN_ENCRYPTION_KEY`(base64 32바이트)로 주입한다. 비면 [enabled]가 false이고, 값이 있는데
 * base64가 아니거나 32바이트가 아니면 기동을 실패시킨다(메시지에 키 값을 넣지 않는다).
 */
class AppleTokenCipher(encodedKey: String) {
    private val key: SecretKeySpec? = encodedKey.takeIf { it.isNotBlank() }?.let {
        val bytes = try { Base64.getDecoder().decode(it.trim()) } catch (_: IllegalArgumentException) { null }
        require(bytes != null && bytes.size == KEY_BYTES) {
            "MANYAK_APPLE_TOKEN_ENCRYPTION_KEY는 base64로 쓴 32바이트 키여야 합니다."
        }
        SecretKeySpec(bytes, "AES")
    }
    private val random = SecureRandom()

    val enabled: Boolean get() = key != null

    fun encrypt(plain: String): String {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, checkNotNull(key) { "암호화 키가 없습니다." }, GCMParameterSpec(TAG_BITS, iv))
        return PREFIX + Base64.getEncoder().encodeToString(iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8)))
    }

    /** 키가 없거나 형식, 키, 태그가 맞지 않으면 null이다. 탈퇴는 그때 코드 경로로 넘어간다(ACCOUNT 4-1-14). */
    fun decrypt(stored: String): String? {
        val secret = key ?: return null
        if (!stored.startsWith(PREFIX)) return null
        return try {
            val bytes = Base64.getDecoder().decode(stored.removePrefix(PREFIX))
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    override fun toString(): String = "AppleTokenCipher(enabled=$enabled)"

    private companion object {
        const val PREFIX = "v1:"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BYTES = 32
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
