package com.knk.manyak.global.security

import com.knk.manyak.auth.config.AuthProperties
import com.knk.manyak.auth.jwt.JwtTokenProvider
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.web.util.matcher.RequestMatcher
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** 선택과 게스트 허용 인증 수준의 판정과 요청자 속성(KNK-2462). */
class OptionalJwtAuthenticationFilterTest {
    private val properties = AuthProperties(
        secret = "test-secret-for-guest-allowed-filter-0123456789",
        issuer = "manyak-test",
        accessTtl = Duration.ofMinutes(30),
        refreshTtl = Duration.ofDays(14),
    )
    private val provider = JwtTokenProvider(properties)
    private val subject = UUID.randomUUID()
    private val entryPoint = ApiAuthenticationEntryPoint(JsonMapper.builder().build())
    private val optionalPath = RequestMatcher { it.servletPath == OPTIONAL }
    private val guestAllowedPath = RequestMatcher { it.servletPath == GUEST_ALLOWED }

    @AfterEach fun clear() = SecurityContextHolder.clearContext()

    @Test
    fun `게스트 허용 경로는 헤더가 없으면 게스트로 남기고 다음 필터로 넘긴다`() {
        val (request, response, chain) = run(GUEST_ALLOWED, authorization = null)

        assertThat(chain.request).isNotNull()
        assertThat(response.status).isEqualTo(200)
        assertThat(AppRequester.of(request)).isEqualTo(AppRequester(AppAuthLevel.GUEST_ALLOWED, guest = true))
        assertThat(SecurityContextHolder.getContext().authentication).isNull()
    }

    @Test
    fun `게스트 허용 경로는 유효한 앱 토큰이면 회원으로 인증한다`() {
        val (request, _, chain) = run(GUEST_ALLOWED, "Bearer ${provider.issueAccessToken(subject)}")

        assertThat(chain.request).isNotNull()
        assertThat(AppRequester.of(request)).isEqualTo(AppRequester(AppAuthLevel.GUEST_ALLOWED, guest = false))
        val authentication = SecurityContextHolder.getContext().authentication as JwtAuthenticationToken
        assertThat(authentication.token.subject).isEqualTo(subject.toString())
    }

    @Test
    fun `게스트 허용 경로는 무효 토큰을 401로 끝내고 다음 필터로 넘기지 않는다`() {
        for (authorization in listOf(
            "Bearer ${expired()}",
            "Bearer forged.access.token",
            "Bearer ${provider.issueAdminToken(subject)}",
            "Basic dXNlcjpwYXNz",
            "Bearer ",
            "",
        )) {
            SecurityContextHolder.clearContext()
            val (request, response, chain) = run(GUEST_ALLOWED, authorization)

            assertThat(response.status).describedAs(authorization).isEqualTo(401)
            assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Bearer")
            assertThat(response.contentAsString).contains("\"code\":\"UNAUTHORIZED\"")
            // 토큰 값은 응답에 싣지 않는다.
            assertThat(response.contentAsString).doesNotContain("forged.access.token")
            assertThat(chain.request).describedAs(authorization).isNull()
            assertThat(AppRequester.of(request)).isNull()
            assertThat(SecurityContextHolder.getContext().authentication).isNull()
        }
    }

    @Test
    fun `게스트 허용 경로에서 Authorization 헤더가 둘이면 401이다`() {
        val request = request(GUEST_ALLOWED, null).apply {
            addHeader("Authorization", "Bearer ${provider.issueAccessToken(subject)}")
            addHeader("Authorization", "Bearer ${provider.issueAccessToken(subject)}")
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        filter(rejectInvalid = true).doFilter(request, response, chain)

        assertThat(response.status).isEqualTo(401)
        assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Bearer")
        assertThat(chain.request).isNull()
    }

    @Test
    fun `무효 토큰 거절을 끄면 게스트 허용 경로의 무효 토큰은 게스트로 처리한다`() {
        val (request, response, chain) = run(GUEST_ALLOWED, "Bearer forged.access.token", rejectInvalid = false)

        assertThat(response.status).isEqualTo(200)
        assertThat(chain.request).isNotNull()
        assertThat(AppRequester.of(request)).isEqualTo(AppRequester(AppAuthLevel.GUEST_ALLOWED, guest = true))
        assertThat(SecurityContextHolder.getContext().authentication).isNull()
    }

    @Test
    fun `무효 토큰 거절을 끄면 Authorization 헤더가 둘인 요청도 게스트로 처리한다`() {
        // 롤백 상태의 차이(#629 배포 절): 켜져 있으면 401, 끄면 유효한 토큰 둘이어도 회원으로 고르지 않고 게스트다.
        val request = request(GUEST_ALLOWED, null).apply {
            addHeader("Authorization", "Bearer ${provider.issueAccessToken(subject)}")
            addHeader("Authorization", "Bearer ${provider.issueAccessToken(subject)}")
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        filter(rejectInvalid = false).doFilter(request, response, chain)

        assertThat(response.status).isEqualTo(200)
        assertThat(chain.request).isNotNull()
        assertThat(AppRequester.of(request)).isEqualTo(AppRequester(AppAuthLevel.GUEST_ALLOWED, guest = true))
        assertThat(SecurityContextHolder.getContext().authentication).isNull()
    }

    @Test
    fun `선택 경로는 무효 토큰을 게스트로 통과시키고 유효한 토큰은 회원으로 남긴다`() {
        val (invalidRequest, invalidResponse, invalidChain) = run(OPTIONAL, "Bearer forged.access.token")
        assertThat(invalidResponse.status).isEqualTo(200)
        assertThat(invalidChain.request).isNotNull()
        assertThat(AppRequester.of(invalidRequest)).isEqualTo(AppRequester(AppAuthLevel.OPTIONAL, guest = true))

        SecurityContextHolder.clearContext()
        val (validRequest, _, _) = run(OPTIONAL, "Bearer ${provider.issueAccessToken(subject)}")
        assertThat(AppRequester.of(validRequest)).isEqualTo(AppRequester(AppAuthLevel.OPTIONAL, guest = false))

        SecurityContextHolder.clearContext()
        val (anonymousRequest, _, _) = run(OPTIONAL, authorization = null)
        assertThat(AppRequester.of(anonymousRequest)).isEqualTo(AppRequester(AppAuthLevel.OPTIONAL, guest = true))
    }

    /**
     * 만료 경계. 앱 토큰 검증기는 시계 오차 60초를 허용한다(JwtTokenProvider의 JwtTimestampValidator).
     * 리소스 서버(필수 경로)와 이 필터(선택, 게스트 허용 경로)는 같은 JwtDecoder 빈을 쓰므로 같은 토큰을 같은 기준으로 판정한다.
     * exp 뒤 60초까지는 유효한 회원 토큰이고 61초부터 무효다. 검증 시계를 고정해 경계를 정확히 본다.
     */
    @Test
    fun `게스트 허용 경로의 만료 경계는 exp 뒤 60초까지 회원이고 61초부터 401이다`() {
        val issuedAt = Instant.parse("2026-12-13T00:00:00Z")
        val token = JwtTokenProvider(properties, Clock.fixed(issuedAt, ZoneOffset.UTC)).issueAccessToken(subject)
        val expiresAt = issuedAt.plus(properties.accessTtl)

        for ((afterExpiry, member) in listOf(0L to true, 59L to true, 60L to true, 61L to false, 90L to false)) {
            SecurityContextHolder.clearContext()
            val decoder = JwtTokenProvider(properties, Clock.fixed(expiresAt.plusSeconds(afterExpiry), ZoneOffset.UTC)).jwtDecoder()
            val request = request(GUEST_ALLOWED, "Bearer $token")
            val response = MockHttpServletResponse()
            val chain = MockFilterChain()

            filter(rejectInvalid = true, decoder = decoder).doFilter(request, response, chain)

            if (member) {
                assertThat(response.status).describedAs("exp+${afterExpiry}s").isEqualTo(200)
                assertThat(AppRequester.of(request)).describedAs("exp+${afterExpiry}s").isEqualTo(AppRequester(AppAuthLevel.GUEST_ALLOWED, guest = false))
            } else {
                assertThat(response.status).describedAs("exp+${afterExpiry}s").isEqualTo(401)
                assertThat(response.getHeader("WWW-Authenticate")).describedAs("exp+${afterExpiry}s").isEqualTo("Bearer")
                assertThat(chain.request).describedAs("exp+${afterExpiry}s").isNull()
            }
        }
    }

    @Test
    fun `선택 경로의 만료 경계는 exp 뒤 60초까지 회원이고 61초부터 게스트로 통과한다`() {
        val issuedAt = Instant.parse("2026-12-13T00:00:00Z")
        val token = JwtTokenProvider(properties, Clock.fixed(issuedAt, ZoneOffset.UTC)).issueAccessToken(subject)
        val expiresAt = issuedAt.plus(properties.accessTtl)

        for ((afterExpiry, guest) in listOf(60L to false, 61L to true)) {
            SecurityContextHolder.clearContext()
            val decoder = JwtTokenProvider(properties, Clock.fixed(expiresAt.plusSeconds(afterExpiry), ZoneOffset.UTC)).jwtDecoder()
            val request = request(OPTIONAL, "Bearer $token")
            val response = MockHttpServletResponse()

            filter(rejectInvalid = true, decoder = decoder).doFilter(request, response, MockFilterChain())

            assertThat(response.status).describedAs("exp+${afterExpiry}s").isEqualTo(200)
            assertThat(AppRequester.of(request)).describedAs("exp+${afterExpiry}s").isEqualTo(AppRequester(AppAuthLevel.OPTIONAL, guest = guest))
        }
    }

    @Test
    fun `Bearer 접두어는 대소문자를 가리지 않는다`() {
        val (validRequest, _, validChain) = run(GUEST_ALLOWED, "bearer ${provider.issueAccessToken(subject)}")
        assertThat(validChain.request).isNotNull()
        assertThat(AppRequester.of(validRequest)).isEqualTo(AppRequester(AppAuthLevel.GUEST_ALLOWED, guest = false))

        SecurityContextHolder.clearContext()
        val (_, forgedResponse, forgedChain) = run(GUEST_ALLOWED, "bearer forged.access.token")
        assertThat(forgedResponse.status).isEqualTo(401)
        assertThat(forgedResponse.getHeader("WWW-Authenticate")).isEqualTo("Bearer")
        assertThat(forgedChain.request).isNull()
    }

    @Test
    fun `두 수준 밖의 경로는 판정하지 않고 요청자 속성도 남기지 않는다`() {
        val (request, response, chain) = run("/api/v1/users/me/credits", "Bearer forged.access.token")

        assertThat(response.status).isEqualTo(200)
        assertThat(chain.request).isNotNull()
        assertThat(AppRequester.of(request)).isNull()
        assertThat(SecurityContextHolder.getContext().authentication).isNull()
    }

    private fun run(path: String, authorization: String?, rejectInvalid: Boolean = true): Triple<MockHttpServletRequest, MockHttpServletResponse, MockFilterChain> {
        val request = request(path, authorization)
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        filter(rejectInvalid).doFilter(request, response, chain)
        return Triple(request, response, chain)
    }

    private fun request(path: String, authorization: String?) = MockHttpServletRequest("POST", path).apply {
        servletPath = path
        if (authorization != null) addHeader("Authorization", authorization)
    }

    private fun filter(rejectInvalid: Boolean, decoder: JwtDecoder = provider.jwtDecoder()) = OptionalJwtAuthenticationFilter(
        jwtDecoder = decoder,
        requestMatcher = optionalPath,
        guestAllowedMatcher = guestAllowedPath,
        rejectInvalidGuestAllowedToken = rejectInvalid,
        authenticationEntryPoint = entryPoint,
    )

    private fun expired(): String =
        JwtTokenProvider(properties, Clock.fixed(Instant.now().minus(Duration.ofDays(1)), ZoneOffset.UTC)).issueAccessToken(subject)

    private companion object {
        const val OPTIONAL = "/api/v1/stories"
        const val GUEST_ALLOWED = "/api/v1/stories/simple"
    }
}
