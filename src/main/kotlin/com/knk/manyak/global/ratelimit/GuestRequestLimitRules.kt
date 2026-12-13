package com.knk.manyak.global.ratelimit

import jakarta.servlet.http.HttpServletRequest
import com.knk.manyak.global.security.AppRequester
import com.knk.manyak.global.security.GuestAllowedRoutes
import org.springframework.http.HttpMethod
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher

/** 상한이 붙는 경로 하나. [pattern]은 로그의 경로로 쓴다(경로 변수 값이 아니라 패턴이라 사용자 입력이 실리지 않는다). */
class GuestRequestLimitRoute(val method: HttpMethod, val pattern: String) {
    private val matcher = PathPatternRequestMatcher.withDefaults().matcher(method, pattern)

    fun matches(request: HttpServletRequest): Boolean = matcher.matches(request)
}

/** 요청자 주소별로 세는 서버 상한 하나와 그 대상 경로. 대상 경로 요청은 모두 같은 카운터 하나로 센다. */
class GuestRequestLimitRule(val id: GuestRequestLimitId, val routes: List<GuestRequestLimitRoute>) {
    fun routeFor(request: HttpServletRequest): GuestRequestLimitRoute? = routes.firstOrNull { it.matches(request) }

    companion object {
        /** BACKEND 1-8 2의 A1(게스트 AI 경로의 합)과 A3(익명 피드백). 게스트 AI 경로는 CHAT, STORY 5-1-1의 게스트 허용 경로다. */
        val DEFAULTS: List<GuestRequestLimitRule> = listOf(
            // A1 대상은 게스트 허용 경로 목록 그대로다. 인증 수준 판정과 한 목록을 쓴다.
            GuestRequestLimitRule(
                GuestRequestLimitId.A1,
                GuestAllowedRoutes.ALL.map { GuestRequestLimitRoute(it.method, it.pattern) },
            ),
            GuestRequestLimitRule(
                GuestRequestLimitId.A3,
                listOf(GuestRequestLimitRoute(HttpMethod.POST, "/api/v1/feedbacks")),
            ),
        )

        /**
         * A4 경고 로그의 경로 이름표. A1, A3 경로 밖에서 본문을 받는 선택 인증 경로의 패턴이다.
         * A4의 대상 판정은 SecurityConfig의 인증 수준 매처가 하고, 이 목록은 로그에 경로 변수 값 대신 패턴을 쓰려고만 둔다.
         */
        val BODY_ROUTES: List<GuestRequestLimitRoute> = listOf(
            GuestRequestLimitRoute(HttpMethod.POST, "/api/v1/chats"),
            GuestRequestLimitRoute(HttpMethod.POST, "/api/v1/chats/batch"),
            GuestRequestLimitRoute(HttpMethod.PATCH, "/api/v1/chats/{chatId}"),
            GuestRequestLimitRoute(HttpMethod.POST, "/api/v1/chats/{chatId}/shares"),
            GuestRequestLimitRoute(HttpMethod.PUT, "/api/v1/stories/simple/storylines/{storylineId}/rating"),
            GuestRequestLimitRoute(HttpMethod.POST, "/api/v1/stories/batch"),
        )
    }
}

/**
 * 게스트 판정(BACKEND 1-8 1). 게스트가 아닌 요청은 어떤 상한에도 세지 않는다.
 * 인증 필터와 탈퇴 계정 거절 뒤에서 부른다. 게스트 허용 경로의 무효 토큰은 그 앞에서 401로 끝난다(KNK-2462).
 */
fun interface GuestRequestPolicy {
    fun isGuest(request: HttpServletRequest): Boolean
}

/**
 * 선택과 게스트 허용 경로는 인증 필터가 요청 속성으로 남긴 [AppRequester.guest]를 그대로 쓴다.
 * 속성이 없는 경로는 유효한 앱 접근 토큰 인증이 없으면 게스트로 본다(관리자 토큰은 앱 토큰 해석기가 거절해 인증이 비어 있다).
 */
class AppRequesterGuestPolicy : GuestRequestPolicy {
    override fun isGuest(request: HttpServletRequest): Boolean =
        AppRequester.of(request)?.guest
            ?: (SecurityContextHolder.getContext().authentication !is JwtAuthenticationToken)
}
