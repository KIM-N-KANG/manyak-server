package com.knk.manyak.global.ratelimit

import com.knk.manyak.global.security.AppAuthLevel
import com.knk.manyak.global.security.AppRequester
import com.knk.manyak.global.security.GuestAllowedRoutes
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import java.time.Instant

/** 게스트 판정은 인증 필터가 남긴 [AppRequester]를 따르고, 속성이 없는 경로만 인증 유무로 정한다(BACKEND 1-8 1). */
class GuestRequestPolicyTests {

    private val policy = AppRequesterGuestPolicy()

    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    private fun request(requester: AppRequester? = null) = MockHttpServletRequest("POST", "/api/v1/feedbacks").apply {
        requester?.let { setAttribute(AppRequester.ATTRIBUTE, it) }
    }

    private fun signInMember() {
        val jwt = Jwt.withTokenValue("t").header("alg", "HS256").subject("member").issuedAt(Instant.EPOCH).expiresAt(Instant.MAX).build()
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(jwt)
    }

    @Test
    fun `인증 필터가 게스트로 정한 요청은 게스트다`() {
        assertThat(policy.isGuest(request(AppRequester(AppAuthLevel.GUEST_ALLOWED, guest = true)))).isTrue()
        assertThat(policy.isGuest(request(AppRequester(AppAuthLevel.OPTIONAL, guest = true)))).isTrue()
    }

    @Test
    fun `인증 필터가 회원으로 정한 요청은 게스트가 아니다`() {
        signInMember()

        assertThat(policy.isGuest(request(AppRequester(AppAuthLevel.GUEST_ALLOWED, guest = false)))).isFalse()
        assertThat(policy.isGuest(request(AppRequester(AppAuthLevel.OPTIONAL, guest = false)))).isFalse()
    }

    @Test
    fun `속성은 인증 상태보다 우선한다`() {
        // 인증 필터가 판정한 값만 본다. 인증 객체가 비어 있어도 회원으로 판정된 요청은 세지 않는다.
        assertThat(policy.isGuest(request(AppRequester(AppAuthLevel.OPTIONAL, guest = false)))).isFalse()
    }

    @Test
    fun `속성이 없는 경로는 유효한 앱 토큰 인증이 없으면 게스트다`() {
        assertThat(policy.isGuest(request())).isTrue()

        signInMember()
        assertThat(policy.isGuest(request())).isFalse()
    }

    @Test
    fun `A1 대상 경로는 게스트 허용 경로 목록과 같은 곳에서 온다`() {
        val a1 = GuestRequestLimitRule.DEFAULTS.single { it.id == GuestRequestLimitId.A1 }

        assertThat(a1.routes.map { it.method to it.pattern })
            .containsExactlyElementsOf(GuestAllowedRoutes.ALL.map { it.method to it.pattern })
    }
}
