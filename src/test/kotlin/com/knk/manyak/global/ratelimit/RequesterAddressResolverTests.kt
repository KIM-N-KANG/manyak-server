package com.knk.manyak.global.ratelimit

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.mock.web.MockHttpServletRequest

/** 요청자 주소 규칙(BACKEND 1-8 3). 공유 비밀과 주소는 시험용 가짜 값이다. */
class RequesterAddressResolverTests {

    private val properties = GuestRequestLimitProperties().apply { bffSharedSecret = SECRET }
    private val resolver = RequesterAddressResolver(properties)

    private fun request(remote: String = "203.0.113.7", secret: String? = null, clientIp: String? = null) =
        MockHttpServletRequest("POST", "/api/v1/feedbacks").apply {
            remoteAddr = remote
            secret?.let { addHeader(RequesterAddressResolver.BFF_SECRET_HEADER, it) }
            clientIp?.let { addHeader(RequesterAddressResolver.CLIENT_IP_HEADER, it) }
        }

    @Test
    fun `공유 비밀이 맞고 주소가 IPv4면 그 주소를 쓴다`() {
        val address = resolver.resolve(request(secret = SECRET, clientIp = "198.51.100.20"))

        assertThat(address.source).isEqualTo(RequesterAddress.Source.BFF)
        assertThat(address.key).isEqualTo("v4:198.51.100.20")
    }

    @Test
    fun `공유 비밀이 맞으면 앞뒤 공백은 지우고 판정한다`() {
        val address = resolver.resolve(request(secret = SECRET, clientIp = " 198.51.100.20 "))

        assertThat(address.key).isEqualTo("v4:198.51.100.20")
    }

    @Test
    fun `IPv6는 64비트 대역으로 묶는다`() {
        val a = resolver.resolve(request(secret = SECRET, clientIp = "2001:db8:1:2:aaaa::1"))
        val b = resolver.resolve(request(secret = SECRET, clientIp = "2001:db8:1:2:ffff:ffff:ffff:ffff"))
        val other = resolver.resolve(request(secret = SECRET, clientIp = "2001:db8:1:3::1"))

        assertThat(a.key).isEqualTo(b.key)
        assertThat(a.key).isNotEqualTo(other.key)
        assertThat(a.key).startsWith("v6:")
    }

    @Test
    fun `IPv4 사상 IPv6 주소는 IPv4로 센다`() {
        val mapped = resolver.resolve(request(secret = SECRET, clientIp = "::ffff:198.51.100.20"))

        assertThat(mapped.key).isEqualTo("v4:198.51.100.20")
    }

    @Test
    fun `공유 비밀이 맞고 주소 헤더가 없으면 주소 불명 BFF 묶음이다`() {
        val address = resolver.resolve(request(secret = SECRET))

        assertThat(address.source).isEqualTo(RequesterAddress.Source.UNKNOWN_BFF)
        assertThat(address.key).isEqualTo(RequesterAddress.UNKNOWN_BFF_KEY)
        assertThat(address.unknownReason).isEqualTo("missing")
    }

    @Test
    fun `공유 비밀이 맞고 주소 헤더가 비어 있으면 주소 불명 BFF 묶음이다`() {
        val address = resolver.resolve(request(secret = SECRET, clientIp = "  "))

        assertThat(address.source).isEqualTo(RequesterAddress.Source.UNKNOWN_BFF)
        assertThat(address.unknownReason).isEqualTo("missing")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "not-an-ip", "localhost", "example.com", "1", "1.2.3", "256.1.1.1", "1.2.3.4.5", "[2001:db8::1]",
            "fe80::1%eth0", "198.51.100.20, 203.0.113.9", "0x7f.0.0.1",
        ],
    )
    fun `공유 비밀이 맞고 주소가 IP 형식이 아니면 주소 불명 BFF 묶음이다`(value: String) {
        val address = resolver.resolve(request(secret = SECRET, clientIp = value))

        assertThat(address.source).isEqualTo(RequesterAddress.Source.UNKNOWN_BFF)
        assertThat(address.key).isEqualTo(RequesterAddress.UNKNOWN_BFF_KEY)
        assertThat(address.unknownReason).isEqualTo("invalid")
    }

    @Test
    fun `지나치게 긴 주소 헤더는 해석하지 않고 형식 오류로 본다`() {
        val address = resolver.resolve(request(secret = SECRET, clientIp = "1".repeat(4096)))

        assertThat(address.source).isEqualTo(RequesterAddress.Source.UNKNOWN_BFF)
        assertThat(address.unknownReason).isEqualTo("invalid")
    }

    @Test
    fun `공유 비밀이 틀리면 주소 헤더를 무시하고 연결 주소를 쓴다`() {
        val address = resolver.resolve(request(secret = "wrong-secret", clientIp = "198.51.100.20"))

        assertThat(address.source).isEqualTo(RequesterAddress.Source.CONNECTION)
        assertThat(address.key).isEqualTo("v4:203.0.113.7")
    }

    @Test
    fun `공유 비밀 헤더가 없으면 주소 헤더를 무시하고 연결 주소를 쓴다`() {
        val address = resolver.resolve(request(clientIp = "198.51.100.20"))

        assertThat(address.source).isEqualTo(RequesterAddress.Source.CONNECTION)
        assertThat(address.key).isEqualTo("v4:203.0.113.7")
    }

    @Test
    fun `공유 비밀 헤더가 빈 값이면 연결 주소를 쓴다`() {
        val address = resolver.resolve(request(secret = "", clientIp = "198.51.100.20"))

        assertThat(address.source).isEqualTo(RequesterAddress.Source.CONNECTION)
    }

    @Test
    fun `서버의 공유 비밀 설정이 비어 있으면 빈 비밀 헤더도 믿지 않는다`() {
        val unset = RequesterAddressResolver(GuestRequestLimitProperties().apply { bffSharedSecret = "" })

        val address = unset.resolve(request(secret = "", clientIp = "198.51.100.20"))

        assertThat(address.source).isEqualTo(RequesterAddress.Source.CONNECTION)
        assertThat(address.key).isEqualTo("v4:203.0.113.7")
    }

    @Test
    fun `공유 비밀 설정이 공백뿐이어도 비어 있는 것으로 본다`() {
        val blank = RequesterAddressResolver(GuestRequestLimitProperties().apply { bffSharedSecret = "   " })

        val address = blank.resolve(request(secret = "   ", clientIp = "198.51.100.20"))

        assertThat(address.source).isEqualTo(RequesterAddress.Source.CONNECTION)
    }

    @Test
    fun `연결 주소가 IPv6면 64비트 대역으로 묶는다`() {
        val a = resolver.resolve(request(remote = "2001:db8:5:6::10"))
        val b = resolver.resolve(request(remote = "2001:db8:5:6::20"))

        assertThat(a.source).isEqualTo(RequesterAddress.Source.CONNECTION)
        assertThat(a.key).isEqualTo(b.key)
    }

    @Test
    fun `설정 변경을 다음 요청부터 반영한다`() {
        properties.bffSharedSecret = "rotated-secret"

        val old = resolver.resolve(request(secret = SECRET, clientIp = "198.51.100.20"))
        val rotated = resolver.resolve(request(secret = "rotated-secret", clientIp = "198.51.100.20"))

        assertThat(old.source).isEqualTo(RequesterAddress.Source.CONNECTION)
        assertThat(rotated.source).isEqualTo(RequesterAddress.Source.BFF)
    }

    private companion object {
        const val SECRET = "test-only-bff-secret"
    }
}
