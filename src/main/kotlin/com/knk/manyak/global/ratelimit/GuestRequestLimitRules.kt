package com.knk.manyak.global.ratelimit

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpMethod
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher

/** 상한이 붙는 경로 하나. [pattern]은 로그의 경로로 쓴다(경로 변수 값이 아니라 패턴이라 사용자 입력이 실리지 않는다). */
class GuestRequestLimitRoute(method: HttpMethod, val pattern: String) {
    private val matcher = PathPatternRequestMatcher.withDefaults().matcher(method, pattern)

    fun matches(request: HttpServletRequest): Boolean = matcher.matches(request)
}

/** 요청자 주소별로 세는 서버 상한 하나와 그 대상 경로. 대상 경로 요청은 모두 같은 카운터 하나로 센다. */
class GuestRequestLimitRule(val id: GuestRequestLimitId, val routes: List<GuestRequestLimitRoute>) {
    fun routeFor(request: HttpServletRequest): GuestRequestLimitRoute? = routes.firstOrNull { it.matches(request) }

    companion object {
        /** BACKEND 1-8 2의 A1(게스트 AI 경로의 합)과 A3(익명 피드백). 게스트 AI 경로는 CHAT, STORY 5-1-1의 게스트 허용 경로다. */
        val DEFAULTS: List<GuestRequestLimitRule> = listOf(
            GuestRequestLimitRule(
                GuestRequestLimitId.A1,
                listOf(
                    GuestRequestLimitRoute(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/stream"),
                    GuestRequestLimitRoute(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/regenerate/stream"),
                    GuestRequestLimitRoute(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/edit/stream"),
                    GuestRequestLimitRoute(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/{turnId}/choices"),
                    GuestRequestLimitRoute(HttpMethod.POST, "/api/v1/stories/simple/storylines"),
                    GuestRequestLimitRoute(HttpMethod.POST, "/api/v1/stories/simple"),
                ),
            ),
            GuestRequestLimitRule(
                GuestRequestLimitId.A3,
                listOf(GuestRequestLimitRoute(HttpMethod.POST, "/api/v1/feedbacks")),
            ),
        )
    }
}

/**
 * 게스트 판정(BACKEND 1-8 1). 게스트가 아닌 요청은 어떤 상한에도 세지 않는다.
 *
 * 인증 필터 뒤에서 부르므로 유효한 앱 접근 토큰의 회원은 이미 인증이 채워져 있다. 게스트 허용 경로의 무효 토큰 거절은
 * 인증 수준 쪽이 이 판정보다 앞에서 맡는다.
 */
fun interface GuestRequestPolicy {
    fun isGuest(request: HttpServletRequest): Boolean
}

/** 유효한 앱 접근 토큰(회원 인증)이 없는 요청을 게스트로 본다. 관리자 토큰은 앱 토큰 해석기가 거절해 인증이 비어 있다. */
class MemberTokenAbsentGuestPolicy : GuestRequestPolicy {
    override fun isGuest(request: HttpServletRequest): Boolean =
        SecurityContextHolder.getContext().authentication !is JwtAuthenticationToken
}
