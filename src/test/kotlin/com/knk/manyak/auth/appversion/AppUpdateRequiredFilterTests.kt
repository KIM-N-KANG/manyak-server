package com.knk.manyak.auth.appversion

import com.knk.manyak.global.observability.RequestCorrelationFilter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import tools.jackson.databind.json.JsonMapper

/** ACCOUNT 5-5-11 요청 거절. 필터만 떼어 미설정과 헤더 조합을 본다. 실제 체인 연결은 통합 테스트가 본다. */
class AppUpdateRequiredFilterTests {
    private val mapper = JsonMapper()
    private val meters = SimpleMeterRegistry()
    private val configured = AppVersionProperties(
        ios = AppVersionProperties.Policy("1.0.0", "1.2.0", "https://apps.apple.com/app/id1"),
        android = AppVersionProperties.Policy("1.12.0", storeUrl = "https://play.google.com/store/apps/details?id=app.manyak"),
    )

    private fun run(
        properties: AppVersionProperties = configured,
        platform: String? = null,
        version: String? = null,
        path: String = "/api/v1/stories/home",
        method: String = "GET",
    ): Pair<MockHttpServletResponse, Boolean> {
        val request = MockHttpServletRequest(method, path).apply {
            servletPath = path
            platform?.let { addHeader(RequestCorrelationFilter.HEADER_PLATFORM, it) }
            version?.let { addHeader(RequestCorrelationFilter.HEADER_APP_VERSION, it) }
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        AppUpdateRequiredFilter(properties, mapper, meters).doFilter(request, response, chain)
        return response to (chain.request != null)
    }

    @Test
    fun `최소 버전보다 낮은 앱 요청은 426 APP_UPDATE_REQUIRED로 거절한다`() {
        val (response, passed) = run(platform = "ios", version = "0.9.9")
        assertThat(passed).isFalse()
        assertThat(response.status).isEqualTo(426)
        val body = mapper.readTree(response.contentAsString)
        assertThat(body["code"].asString()).isEqualTo("APP_UPDATE_REQUIRED")
        assertThat(body["status"].asInt()).isEqualTo(426)
        assertThat(body["path"].asString()).isEqualTo("/api/v1/stories/home")
        assertThat(body["details"].isEmpty).isTrue()
        assertThat(meters.counter("manyak.app.update.required", "platform", "ios").count()).isEqualTo(1.0)
    }

    @Test
    fun `플랫폼 헤더 없이 앱 버전만 보내는 옛 Android 앱도 Android 최소 버전으로 판정한다`() {
        assertThat(run(version = "1.11.0").first.status).isEqualTo(426)
        assertThat(run(platform = "desktop", version = "1.11.0").first.status).isEqualTo(426)
        assertThat(run(version = "1.12.0").second).isTrue()
    }

    @Test
    fun `제외 경로와 접두만 같은 경로는 경로 경계로 갈라 판정한다`() {
        for (path in listOf("/api/v1/app-version-policies-extra", "/api/v1/app-version-policiesX", "/api/v1/webhooksX", "/api/v1/admin-x")) {
            val (response, passed) = run(platform = "ios", version = "0.1.0", path = path)
            assertThat(passed).`as`(path).isFalse()
            assertThat(response.status).`as`(path).isEqualTo(426)
        }
    }

    @Test
    fun `최소 버전 이상, 헤더 없음, 형식 아님, 웹, 미설정, 정책 조회, 웹훅, 관리자, 제외 경로는 막지 않는다`() {
        val passes = listOf(
            run(platform = "ios", version = "1.0.0"),
            run(platform = "ios", version = "1.1.0"),
            run(platform = "ios"),
            run(),
            run(platform = "ios", version = "0.9.0-beta"),
            run(platform = "web", version = "0.1.0"),
            run(properties = AppVersionProperties(), platform = "ios", version = "0.1.0"),
            run(platform = "ios", version = "0.1.0", path = "/api/v1/app-version-policies/ios"),
            run(platform = "ios", version = "0.1.0", path = "/api/v1/app-version-policies"),
            run(platform = "ios", version = "0.1.0", path = "/api/v1/webhooks/app-store", method = "POST"),
            run(version = "0.1.0", path = "/api/v1/webhooks/google-play", method = "POST"),
            run(platform = "android", version = "0.1.0", path = "/api/v1/admin/stories"),
            run(platform = "ios", version = "0.1.0", path = "/actuator/health"),
            run(platform = "ios", version = "0.1.0", method = "OPTIONS"),
        )
        assertThat(passes).allSatisfy { (response, passed) ->
            assertThat(passed).isTrue()
            assertThat(response.status).isEqualTo(200)
        }
    }
}
