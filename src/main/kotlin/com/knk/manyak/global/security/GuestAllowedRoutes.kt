package com.knk.manyak.global.security

import org.springframework.http.HttpMethod
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
import org.springframework.security.web.util.matcher.RequestMatcher

/** 메서드와 경로 패턴 하나. 패턴은 로그에도 쓰인다(경로 변수 값이 아니라 패턴이라 사용자 입력이 실리지 않는다). */
data class AppRoute(val method: HttpMethod, val pattern: String) {
    fun matcher(): RequestMatcher = PathPatternRequestMatcher.withDefaults().matcher(method, pattern)
}

/**
 * 게스트 허용 경로(CHAT 4-2-1, STORY 4-2-1)의 단일 목록. AI를 부르는 게스트 경로다.
 * 인증 수준 판정(SecurityConfig의 GUEST_ALLOWED_MATCHERS)과 게스트 요청 제한 A1(BACKEND 1-8)이 모두 이 목록에서 만든다.
 */
object GuestAllowedRoutes {
    val ALL: List<AppRoute> = listOf(
        AppRoute(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/stream"),
        AppRoute(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/regenerate/stream"),
        AppRoute(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/edit/stream"),
        AppRoute(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/{turnId:\\d+}/choices"),
        AppRoute(HttpMethod.POST, "/api/v1/stories/simple/storylines"),
        AppRoute(HttpMethod.POST, "/api/v1/stories/simple"),
    )
}
