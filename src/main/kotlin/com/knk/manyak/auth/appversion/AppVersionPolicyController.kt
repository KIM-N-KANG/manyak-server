package com.knk.manyak.auth.appversion

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@Tag(name = "App", description = "앱 버전 정책 API")
@RestController
@RequestMapping(AppVersionPolicyController.PATH)
class AppVersionPolicyController(private val properties: AppVersionProperties) {
    @Operation(
        summary = "앱 버전 정책 조회",
        description = "로그인 없이 플랫폼의 최소 버전, 권장 버전과 스토어 링크를 반환합니다. 값이 없으면 null이며 최소 버전이 null이면 업데이트를 요구하지 않습니다. " +
            "이 경로는 최소 버전 미만 앱의 요청 거절(426 APP_UPDATE_REQUIRED) 대상이 아닙니다.",
    )
    @ApiResponses(value = [
        ApiResponse(responseCode = "200", description = "조회 성공", content = [Content(schema = Schema(implementation = AppVersionPolicyResponse::class))]),
        ApiResponse(responseCode = "400", description = "지원하지 않는 플랫폼", content = [Content(schema = Schema(hidden = true))]),
    ])
    @GetMapping("/{platform}")
    fun getAppVersionPolicy(
        @Parameter(description = "`ios` 또는 `android`", example = "ios") @PathVariable platform: String,
    ): AppVersionPolicyResponse {
        val policy = properties.of(platform) ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "지원하지 않는 플랫폼입니다.")
        return AppVersionPolicyResponse(
            platform = platform,
            minimumVersion = policy.minimumVersion?.toString(),
            recommendedVersion = policy.recommendedVersion?.toString(),
            storeUrl = policy.storeUrl,
        )
    }

    companion object {
        const val PATH = "/api/v1/app-version-policies"
    }
}

@Schema(description = "앱 버전 정책")
data class AppVersionPolicyResponse(
    @field:Schema(description = "요청한 플랫폼", example = "ios")
    val platform: String,
    @field:Schema(description = "이보다 낮으면 필수 업데이트. 세 자리로 정규화한 마케팅 버전. 없으면 null", example = "1.0.0", nullable = true)
    val minimumVersion: String?,
    @field:Schema(description = "이보다 낮으면 닫을 수 있는 업데이트 안내. 없으면 null", example = "1.1.0", nullable = true)
    val recommendedVersion: String?,
    @field:Schema(description = "업데이트 화면에서 여는 스토어 링크. 없으면 null", example = "https://apps.apple.com/app/id0000000000", nullable = true)
    val storeUrl: String?,
)
