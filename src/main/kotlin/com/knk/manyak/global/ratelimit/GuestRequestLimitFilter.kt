package com.knk.manyak.global.ratelimit

import com.knk.manyak.global.error.ApiErrorResponse
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.ObjectMapper

/**
 * 게스트 요청의 주소별 상한(BACKEND 1-8). 앱 보안 체인에서 인증과 탈퇴 계정 거절 뒤, 컨트롤러 앞에 둔다.
 *
 * 막기 단계의 초과는 공통 오류 형식의 429 `TOO_MANY_REQUESTS`와 `Retry-After`로 끝내 본 처리(체험, 이프, AI 호출, 스트림)에 닿지 않는다.
 * 필터 응답이라 전역 오류 핸들러를 타지 않으므로 같은 형식을 직접 쓴다.
 */
class GuestRequestLimitFilter(
    private val limiter: GuestRequestLimiter,
    private val objectMapper: ObjectMapper,
) : OncePerRequestFilter() {

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, filterChain: FilterChain) {
        val verdict = limiter.check(request)
        if (verdict is GuestRequestLimitVerdict.Reject) {
            response.status = HttpStatus.TOO_MANY_REQUESTS.value()
            response.setHeader(HttpHeaders.RETRY_AFTER, verdict.retryAfterSeconds.toString())
            response.contentType = MediaType.APPLICATION_JSON_VALUE
            response.characterEncoding = Charsets.UTF_8.name()
            response.writer.write(
                objectMapper.writeValueAsString(
                    ApiErrorResponse(
                        status = HttpStatus.TOO_MANY_REQUESTS.value(),
                        code = HttpStatus.TOO_MANY_REQUESTS.name,
                        message = MESSAGE,
                        path = request.requestURI,
                    ),
                ),
            )
            return
        }
        filterChain.doFilter(request, response)
    }

    companion object {
        const val MESSAGE = "요청이 너무 많습니다. 잠시 후 다시 시도해 주세요."
    }
}
