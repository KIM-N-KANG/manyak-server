package com.knk.manyak.auth.appversion

import com.knk.manyak.global.observability.RequestCorrelationFilter
import com.knk.manyak.support.IntegrationTest
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.client.RestTestClient

/** ACCOUNT 5-5-11. 기본 테스트 설정은 iOS와 Android 최소 1.0.0, 권장 1.2.0이다. */
class AppVersionPolicyIntegrationTests : IntegrationTest() {
    @Autowired
    private lateinit var client: RestTestClient

    @Test
    fun `정책은 로그인 없이 조회하고 만료되거나 위조된 토큰이 붙어도 200이다`() {
        client.get().uri("/api/v1/app-version-policies/ios")
            .header("Authorization", "Bearer not-a-token")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.platform").isEqualTo("ios")
            .jsonPath("$.minimumVersion").isEqualTo("1.0.0")
            .jsonPath("$.recommendedVersion").isEqualTo("1.2.0")
            .jsonPath("$.storeUrl").isEqualTo("https://apps.apple.com/app/id0000000000")
        client.get().uri("/api/v1/app-version-policies/android")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.storeUrl").isEqualTo("https://play.google.com/store/apps/details?id=app.manyak")
    }

    @Test
    fun `지원하지 않는 플랫폼은 400이다`() {
        for (platform in listOf("web", "IOS", "desktop")) {
            client.get().uri("/api/v1/app-version-policies/$platform").exchange().expectStatus().isBadRequest
        }
    }

    @Test
    fun `최소 버전 미만 앱은 정책 조회만 되고 다른 요청은 인증 판정 전에 426이다`() {
        client.get().uri("/api/v1/app-version-policies/ios")
            .header(RequestCorrelationFilter.HEADER_PLATFORM, "ios")
            .header(RequestCorrelationFilter.HEADER_APP_VERSION, "0.9.0")
            .exchange()
            .expectStatus().isOk
        client.get().uri("/api/v1/stories/home")
            .header(RequestCorrelationFilter.HEADER_PLATFORM, "ios")
            .header(RequestCorrelationFilter.HEADER_APP_VERSION, "0.9.0")
            .exchange()
            .expectStatus().isEqualTo(426)
            .expectBody()
            .jsonPath("$.code").isEqualTo("APP_UPDATE_REQUIRED")
        // 인증 필수 경로도 토큰 없이 401이 아니라 426이다.
        client.get().uri("/api/v1/auth/me")
            .header(RequestCorrelationFilter.HEADER_APP_VERSION, "0.5.0")
            .exchange()
            .expectStatus().isEqualTo(426)
    }

    @Test
    fun `최소 버전 이상이거나 버전 헤더가 없으면 평소대로 처리한다`() {
        client.get().uri("/api/v1/stories/home")
            .header(RequestCorrelationFilter.HEADER_PLATFORM, "ios")
            .header(RequestCorrelationFilter.HEADER_APP_VERSION, "1.0.0")
            .exchange()
            .expectStatus().isOk
        client.get().uri("/api/v1/stories/home")
            .header(RequestCorrelationFilter.HEADER_PLATFORM, "ios")
            .exchange()
            .expectStatus().isOk
    }
}
