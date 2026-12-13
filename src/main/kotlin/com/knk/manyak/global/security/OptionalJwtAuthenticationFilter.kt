package com.knk.manyak.global.security

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.security.authentication.BadCredentialsException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtException
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.util.matcher.RequestMatcher
import org.springframework.web.filter.OncePerRequestFilter

/**
 * 선택(`OPTIONAL`)과 게스트 허용(`GUEST_ALLOWED`) 인증 수준의 판정 필터. 두 수준 모두 이 필터 한 곳에서 요청자를 정하고
 * [AppRequester]를 요청 속성에 남긴다.
 *
 * - 선택 경로([requestMatcher]): 유효한 access 토큰이면 principal(Jwt)을 채우고, 토큰이 없거나 만료·위조면 익명으로 통과한다.
 * - 게스트 허용 경로([guestAllowedMatcher]): `Authorization` 헤더가 없으면 게스트, 유효한 앱 access 토큰이면 회원이다.
 *   헤더가 있는데 유효한 앱 토큰이 아니면(만료, 위조, 관리자 토큰, Bearer가 아닌 값, 빈 값, 헤더 여럿) 401로 끝낸다.
 *   공개 입구는 헤더 유무로 게스트를 가르므로 아무 헤더나 붙여 게스트 상한을 피하지 못하게 하려는 것이다(BE-062).
 *   [rejectInvalidGuestAllowedToken]이 false면 이 거절을 끄고 선택 경로처럼 익명으로 처리한다(롤백 스위치).
 *
 * 두 경로 모두 SecurityConfig의 bearerTokenResolver가 토큰 resolve를 건너뛰므로(RS 필터의 401 차단), 인증 시도는 이 필터만 한다.
 * 401 본문과 로그는 [authenticationEntryPoint]가 쓰며 토큰 값을 남기지 않는다.
 */
class OptionalJwtAuthenticationFilter(
    private val jwtDecoder: JwtDecoder,
    private val requestMatcher: RequestMatcher,
    private val guestAllowedMatcher: RequestMatcher = RequestMatcher { false },
    private val rejectInvalidGuestAllowedToken: Boolean = false,
    private val authenticationEntryPoint: AuthenticationEntryPoint? = null,
) : OncePerRequestFilter() {
    private val converter = JwtAuthenticationConverter()

    init {
        require(!rejectInvalidGuestAllowedToken || authenticationEntryPoint != null) {
            "게스트 허용 경로의 무효 토큰을 거절하려면 인증 실패 응답이 필요합니다."
        }
    }

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        if (SecurityContextHolder.getContext().authentication == null) {
            when {
                guestAllowedMatcher.matches(request) -> if (!authenticateGuestAllowed(request, response)) return
                requestMatcher.matches(request) -> authenticateOptional(request)
            }
        }
        filterChain.doFilter(request, response)
    }

    private fun authenticateOptional(request: HttpServletRequest) {
        val jwt = resolveBearer(request)?.let(::decodeOrNull)
        jwt?.let(::authenticate)
        request.setAttribute(AppRequester.ATTRIBUTE, AppRequester(AppAuthLevel.OPTIONAL, guest = jwt == null))
    }

    /** 다음 필터로 넘겨도 되면 true. 401을 쓰고 끝냈으면 false. */
    private fun authenticateGuestAllowed(request: HttpServletRequest, response: HttpServletResponse): Boolean {
        val headers = request.getHeaders(HttpHeaders.AUTHORIZATION)?.toList().orEmpty()
        if (headers.isEmpty()) {
            request.setAttribute(AppRequester.ATTRIBUTE, AppRequester(AppAuthLevel.GUEST_ALLOWED, guest = true))
            return true
        }
        var failure: JwtException? = null
        val jwt = headers.singleOrNull()?.let(::bearerValue)?.let { token ->
            try {
                jwtDecoder.decode(token)
            } catch (ex: JwtException) {
                failure = ex
                null
            }
        }
        if (jwt != null) {
            authenticate(jwt)
            request.setAttribute(AppRequester.ATTRIBUTE, AppRequester(AppAuthLevel.GUEST_ALLOWED, guest = false))
            return true
        }
        if (!rejectInvalidGuestAllowedToken) {
            request.setAttribute(AppRequester.ATTRIBUTE, AppRequester(AppAuthLevel.GUEST_ALLOWED, guest = true))
            return true
        }
        // 원인은 클래스만 기록되도록 엔트리 포인트에 넘긴다(메시지와 토큰은 남기지 않음).
        val rejection = failure?.let { BadCredentialsException(INVALID_MESSAGE, it) } ?: BadCredentialsException(INVALID_MESSAGE)
        requireNotNull(authenticationEntryPoint).commence(request, response, rejection)
        return false
    }

    private fun authenticate(jwt: Jwt) {
        SecurityContextHolder.getContext().authentication = converter.convert(jwt)
    }

    private fun decodeOrNull(token: String): Jwt? = try {
        jwtDecoder.decode(token)
    } catch (ex: JwtException) {
        // 선택 경로의 무효/만료 토큰 → 무시하고 익명 통과(401 없음).
        null
    }

    private fun resolveBearer(request: HttpServletRequest): String? =
        request.getHeader(HttpHeaders.AUTHORIZATION)?.let(::bearerValue)

    private fun bearerValue(header: String): String? =
        if (header.startsWith(BEARER_PREFIX, ignoreCase = true)) {
            header.substring(BEARER_PREFIX.length).trim().ifEmpty { null }
        } else {
            null
        }

    private companion object {
        const val BEARER_PREFIX = "Bearer "
        const val INVALID_MESSAGE = "유효하지 않은 인증입니다."
    }
}
