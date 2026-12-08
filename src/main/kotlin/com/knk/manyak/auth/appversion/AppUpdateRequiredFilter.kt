package com.knk.manyak.auth.appversion

import com.knk.manyak.global.error.ApiErrorCodes
import com.knk.manyak.global.error.ApiErrorResponse
import com.knk.manyak.global.observability.RequestCorrelationFilter
import com.knk.manyak.global.observability.RequestPlatform
import io.micrometer.core.instrument.MeterRegistry
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.ObjectMapper

/**
 * 최소 버전보다 낮은 앱의 요청을 426 `APP_UPDATE_REQUIRED`로 거절한다(ACCOUNT 4-1-18, 4-2-1).
 *
 * 상관관계 필터 다음, 보안 체인보다 먼저 실행해 인증 여부와 관계없이 같은 응답을 준다. 다음 요청은 막지 않는다.
 * - 판정 플랫폼이 `ios`, `android`가 아님(웹, 헤더 없음)
 * - 그 플랫폼의 최소 버전이 비어 있음
 * - 앱 버전 헤더가 없거나 마케팅 버전 형식이 아님(헤더를 보내지 않는 옛 앱)
 * - 정책 조회 경로, 외부 웹훅과 관리자 경로(앱 요청이 아님), `/api/v1/` 밖의 경로, CORS 사전 요청
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class AppUpdateRequiredFilter(
    private val properties: AppVersionProperties,
    private val objectMapper: ObjectMapper,
    private val meters: MeterRegistry,
) : OncePerRequestFilter() {

    override fun shouldNotFilter(request: HttpServletRequest): Boolean {
        val path = request.servletPath
        return request.method == "OPTIONS" || !path.startsWith("/api/v1/") ||
            path == AppVersionPolicyController.PATH || EXCLUDED_PREFIXES.any { path.startsWith(it) }
    }

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, filterChain: FilterChain) {
        val rawVersion = request.getHeader(RequestCorrelationFilter.HEADER_APP_VERSION)
        val platform = RequestPlatform.resolve(request.getHeader(RequestCorrelationFilter.HEADER_PLATFORM), rawVersion)
        val minimum = properties.of(platform)?.minimumVersion
        val version = AppVersion.parse(rawVersion)
        if (minimum == null || version == null || version >= minimum) {
            filterChain.doFilter(request, response)
            return
        }
        meters.counter("manyak.app.update.required", "platform", platform).increment()
        response.status = UPGRADE_REQUIRED
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        response.writer.write(objectMapper.writeValueAsString(ApiErrorResponse(
            status = UPGRADE_REQUIRED, code = ApiErrorCodes.APP_UPDATE_REQUIRED,
            message = "앱을 최신 버전으로 업데이트해 주세요.", path = request.requestURI,
        )))
    }

    private companion object {
        val UPGRADE_REQUIRED = HttpStatus.UPGRADE_REQUIRED.value()
        // 경로 경계까지 본다. `/api/v1/app-version-policies-extra` 같은 경로는 판정한다.
        val EXCLUDED_PREFIXES = listOf("${AppVersionPolicyController.PATH}/", "/api/v1/webhooks/", "/api/v1/admin/")
    }
}
