package com.knk.manyak.global.ratelimit

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * 요청자 주소를 로그와 저장소 키에 쓸 해시로 바꾼다(BACKEND 1-8 5). 기기 식별자 해시([com.knk.manyak.global.observability.DeviceIdHasher])와
 * 같은 방식(같은 pepper, SHA-256 앞 16자)이며 접두사만 다르다. 주소 원문은 어디에도 남기지 않는다.
 */
class RequesterAddressHasher(private val pepper: String) {
    fun hash(address: RequesterAddress): String =
        if (address.source == RequesterAddress.Source.UNKNOWN_BFF) RequesterAddress.UNKNOWN_BFF_KEY else hash(address.key)

    fun hash(key: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest((pepper + key).toByteArray(StandardCharsets.UTF_8))
        return PREFIX + bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }.take(HASH_LENGTH)
    }

    companion object {
        const val PREFIX = "addr_hash_"
        private const val HASH_LENGTH = 16
    }
}
