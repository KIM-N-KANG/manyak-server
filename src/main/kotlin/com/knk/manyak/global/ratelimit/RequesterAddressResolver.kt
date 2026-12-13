package com.knk.manyak.global.ratelimit

import jakarta.servlet.http.HttpServletRequest
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.security.MessageDigest

/**
 * 요청자 주소(BACKEND 1-8 3).
 *
 * [key]는 상한을 세는 단위다. IPv4는 주소 하나, IPv6는 앞 64비트 대역 하나, 주소 불명 BFF 요청은 모두 [UNKNOWN_BFF_KEY] 하나다.
 * 주소 원문이 담기므로 로그, 지표, 저장소 키에는 [RequesterAddressHasher]의 해시만 쓴다.
 */
data class RequesterAddress(val key: String, val source: Source, val unknownReason: String? = null) {
    enum class Source(val tag: String) {
        /** 공유 비밀이 맞는 웹 BFF가 실은 주소. */
        BFF("bff"),

        /** 공유 비밀이 맞는데 주소가 없거나 IP 형식이 아님. */
        UNKNOWN_BFF("unknown_bff"),

        /** 연결 주소. 내부 대역 프록시가 넘긴 X-Forwarded-For는 Tomcat RemoteIpValve가 이미 반영했다. */
        CONNECTION("connection"),
    }

    companion object {
        const val UNKNOWN_BFF_KEY = "unknown_bff"
    }
}

/**
 * 요청자 주소를 정한다(BACKEND 1-8 3, ACCOUNT 4-2-1 요청 헤더).
 *
 * - `X-Manyak-Bff-Secret`이 BFF 공유 비밀과 같을 때만 `X-Manyak-Client-Ip`를 믿는다. 비교는 상수 시간이다.
 * - 비밀은 맞는데 주소가 없거나 IP 형식이 아니면 주소 불명 BFF 묶음 하나로 센다.
 * - 비밀이 없거나 다르거나 서버 설정이 비어 있으면 주소 헤더를 무시하고 연결 주소(`request.remoteAddr`)를 쓴다.
 *   연결 주소는 `server.forward-headers-strategy: native`의 RemoteIpValve가 바로 앞 연결이 내부 대역일 때만 X-Forwarded-For로 바꾼다.
 */
class RequesterAddressResolver(private val properties: GuestRequestLimitProperties) {

    fun resolve(request: HttpServletRequest): RequesterAddress {
        if (!bffSecretMatches(request.getHeader(BFF_SECRET_HEADER))) {
            return connectionAddress(request.remoteAddr)
        }
        val raw = request.getHeader(CLIENT_IP_HEADER)?.trim()
        if (raw.isNullOrEmpty()) {
            return RequesterAddress(RequesterAddress.UNKNOWN_BFF_KEY, RequesterAddress.Source.UNKNOWN_BFF, "missing")
        }
        val address = parseLiteral(raw)
            ?: return RequesterAddress(RequesterAddress.UNKNOWN_BFF_KEY, RequesterAddress.Source.UNKNOWN_BFF, "invalid")
        return RequesterAddress(keyOf(address), RequesterAddress.Source.BFF)
    }

    private fun bffSecretMatches(supplied: String?): Boolean {
        val secret = properties.bffSharedSecret
        if (secret.isBlank() || supplied == null) return false
        return MessageDigest.isEqual(secret.toByteArray(Charsets.UTF_8), supplied.toByteArray(Charsets.UTF_8))
    }

    private fun connectionAddress(remoteAddr: String?): RequesterAddress {
        val address = remoteAddr?.let(::parseLiteral)
        // 컨테이너가 준 연결 주소는 늘 IP 형식이다. 아니면 그 값 하나를 따로 센다(키는 해시로만 쓰인다).
        val key = address?.let(::keyOf) ?: "raw:${remoteAddr.orEmpty()}"
        return RequesterAddress(key, RequesterAddress.Source.CONNECTION)
    }

    private fun keyOf(address: InetAddress): String = when (address) {
        is Inet4Address -> "v4:${address.hostAddress}"
        is Inet6Address -> "v6:" + address.address.copyOf(IPV6_PREFIX_BYTES).joinToString("") { "%02x".format(it.toInt() and 0xFF) } + "/64"
        else -> "raw:${address.hostAddress}"
    }

    companion object {
        const val BFF_SECRET_HEADER = "X-Manyak-Bff-Secret"
        const val CLIENT_IP_HEADER = "X-Manyak-Client-Ip"

        private const val IPV6_PREFIX_BYTES = 8

        // IPv6 텍스트 표기의 최대 길이(IPv4 사상 포함 45자). 넘으면 해석하지 않는다.
        private const val MAX_LITERAL_LENGTH = 45
        private val IPV4_DOTTED_QUAD = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
        private val IPV6_CHARS = Regex("""^[0-9A-Fa-f:.]+$""")

        /**
         * IP 리터럴만 받는다. 이름 조회(DNS)는 하지 않는다. IPv4는 점 네 개로 나눈 10진수만, IPv6는 영역 식별자(%)와 대괄호 없이만 받는다.
         */
        fun parseLiteral(value: String): InetAddress? {
            if (value.isEmpty() || value.length > MAX_LITERAL_LENGTH) return null
            val looksValid = if (value.contains(':')) IPV6_CHARS.matches(value) else IPV4_DOTTED_QUAD.matches(value)
            if (!looksValid) return null
            return runCatching { InetAddress.ofLiteral(value) }.getOrNull()
        }
    }
}
