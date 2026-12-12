package com.knk.manyak.global.observability.slack

import com.knk.manyak.global.observability.RequestCorrelationFilter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.io.File
import java.net.InetAddress

/** platform 2-2의 3. 플랫폼, 국가, 언어. 국가 DB는 테스트 조회기로 바꾼다. */
class OpsRequestContextTests {
    private val lookups = mutableListOf<InetAddress>()
    private val resolver = OpsRequestContextResolver { address ->
        lookups += address
        if (address == InetAddress.ofLiteral("203.0.113.7")) "NZ" else null
    }

    @AfterEach fun reset() = RequestContextHolder.resetRequestAttributes()

    private fun request(platform: String? = null, appVersion: String? = null, vararg headers: Pair<String, String>, remote: String = "10.42.0.9") =
        MockHttpServletRequest("POST", "/api/v1/x").apply {
            remoteAddr = remote
            platform?.let { addHeader(RequestCorrelationFilter.HEADER_PLATFORM, it) }
            appVersion?.let { addHeader(RequestCorrelationFilter.HEADER_APP_VERSION, it) }
            headers.forEach { (name, value) -> addHeader(name, value) }
        }

    @Test fun `웹은 Vercel 국가 헤더, 앱은 클라이언트 주소(remoteAddr)를 국가 DB로 조회한다`() {
        assertThat(resolver.of(request("web", null, "x-vercel-ip-country" to "JP")))
            .isEqualTo(OpsRequestContext("web", "JP", null))
        assertThat(resolver.of(request("ios", "1.0.0", remote = "203.0.113.7")))
            .isEqualTo(OpsRequestContext("ios", "NZ", null, "1.0.0"))
        // 플랫폼 헤더 없이 앱 버전만 보내는 옛 Android 앱
        assertThat(resolver.of(request(null, "1.9.2", remote = "203.0.113.7"))).isEqualTo(OpsRequestContext("android", "NZ", null, "1.9.2"))
    }

    @Test fun `X-Forwarded-For는 직접 읽지 않는다(프록시 처리는 Tomcat RemoteIpValve 몫)`() {
        assertThat(resolver.of(request("ios", null, "X-Forwarded-For" to "203.0.113.7", remote = "10.42.0.9")).country).isNull()
        assertThat(lookups).containsExactly(InetAddress.ofLiteral("10.42.0.9"))
    }

    @Test fun `국가는 두 글자 대문자만 쓰고 못 찾거나 형식이 아니면 빼며 주소 아닌 값은 조회하지 않는다`() {
        assertThat(resolver.of(request("web", null, "x-vercel-ip-country" to "jp")).country).isNull()
        assertThat(resolver.of(request("web", null, "x-vercel-ip-country" to "XYZ")).country).isNull()
        assertThat(resolver.of(request("ios", null, remote = "198.51.100.1")).country).isNull()
        lookups.clear()
        for (value in listOf("example.com", "bad.cafe", "")) {
            assertThat(resolver.of(request("android", null, remote = value)).country).`as`(value).isNull()
        }
        assertThat(lookups).isEmpty()
        // 웹이 아닌 요청의 Vercel 헤더, 앱이 아닌 요청의 클라이언트 주소는 보지 않는다.
        assertThat(resolver.of(request("ios", null, "x-vercel-ip-country" to "JP")).country).isNull()
        assertThat(resolver.of(request("web", null, remote = "203.0.113.7")).country).isNull()
        assertThat(resolver.of(request(null, null, remote = "203.0.113.7")))
            .isEqualTo(OpsRequestContext(null, null, null))
    }

    @Test fun `언어는 Accept-Language 첫 항목의 언어 부분을 소문자로 쓰고 형식이 아니면 뺀다`() {
        fun language(value: String) = resolver.of(request("web", null, "Accept-Language" to value)).language
        assertThat(language("ko-KR,en;q=0.8")).isEqualTo("ko")
        assertThat(language("EN-us")).isEqualTo("en")
        assertThat(language("ja;q=0.9")).isEqualTo("ja")
        assertThat(listOf("*", "123", "", "x-klingon", "<b>").map(::language)).containsOnlyNulls()
    }

    @Test fun `버전은 앱 버전 헤더이고 1~50자가 아니면 뺀다`() {
        assertThat(resolver.of(request("web", "2026.12.1")).appVersion).isEqualTo("2026.12.1")
        assertThat(resolver.of(request("ios", "x".repeat(51))).appVersion).isNull()
        assertThat(resolver.of(request("ios", "")).appVersion).isNull()
    }

    @Test fun `현재 요청이 없으면 빈 문맥이고 있으면 그 요청을 읽는다`() {
        assertThat(resolver.current()).isEqualTo(OpsRequestContext.NONE)
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request("web", null, "Accept-Language" to "ko")))
        assertThat(resolver.current()).isEqualTo(OpsRequestContext("web", null, "ko"))
    }

    @Test fun `국가 DB 파일이 없으면 국가를 빼고 기동은 정상이다`() {
        val lookup = MmdbIpCountryLookup(File("/nonexistent/dbip-country-lite.mmdb"))
        assertThat(lookup.countryOf(InetAddress.ofLiteral("203.0.113.7"))).isNull()
    }
}
