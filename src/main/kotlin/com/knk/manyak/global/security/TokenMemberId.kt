package com.knk.manyak.global.security

import com.knk.manyak.global.util.parsePublicIdOrNull
import org.springframework.core.MethodParameter
import org.springframework.http.HttpHeaders
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtException
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.stereotype.Component
import org.springframework.web.bind.support.WebDataBinderFactory
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.method.support.ModelAndViewContainer

/**
 * 토큰을 읽지 않는 공개 경로(SecurityConfig의 BEARER_SKIP)에서도 유효한 앱 접근 토큰이 있으면 그 회원의 내부 PK를 주입한다.
 * 토큰이 없거나 만료, 위조, 관리자 토큰이면 null이다. 인증 수준은 바꾸지 않으므로 401, 403(탈퇴, 동의 게이트)으로 바꾸지 않는다.
 *
 * 응답을 요청 회원마다 조금 다르게 하되 인증은 요구하지 않는 경로에만 쓴다. 지금은 홈 목록의 차단 제외뿐이다(STORY 4-1-1, KNK-2477).
 * 신원을 권한 판정에 쓰는 경로는 [CurrentUserId]를 쓴다.
 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
annotation class TokenMemberId

@Component
class TokenMemberIdArgumentResolver(
    private val jwtDecoder: JwtDecoder,
    private val accountAccess: AccountAccessPort,
) : HandlerMethodArgumentResolver {

    override fun supportsParameter(parameter: MethodParameter): Boolean =
        parameter.hasParameterAnnotation(TokenMemberId::class.java) &&
            parameter.parameterType == Long::class.javaObjectType

    override fun resolveArgument(
        parameter: MethodParameter,
        mavContainer: ModelAndViewContainer?,
        webRequest: NativeWebRequest,
        binderFactory: WebDataBinderFactory?,
    ): Long? {
        val subject = (SecurityContextHolder.getContext().authentication as? JwtAuthenticationToken)?.token?.subject
            ?: bearer(webRequest)?.let(::subjectOrNull)
            ?: return null
        return parsePublicIdOrNull(subject)?.let(accountAccess::userIdOf)
    }

    private fun bearer(webRequest: NativeWebRequest): String? {
        val headers = webRequest.getHeaderValues(HttpHeaders.AUTHORIZATION)?.toList().orEmpty()
        val header = headers.singleOrNull() ?: return null
        if (!header.startsWith(BEARER_PREFIX, ignoreCase = true)) return null
        return header.substring(BEARER_PREFIX.length).trim().ifEmpty { null }
    }

    // 무효 토큰은 익명과 같다. 토큰 값과 오류 메시지는 남기지 않는다.
    private fun subjectOrNull(token: String): String? = try {
        jwtDecoder.decode(token).subject
    } catch (_: JwtException) {
        null
    }

    private companion object {
        const val BEARER_PREFIX = "Bearer "
    }
}
