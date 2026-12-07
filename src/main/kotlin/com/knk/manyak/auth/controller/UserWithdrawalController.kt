package com.knk.manyak.auth.controller

import com.knk.manyak.global.security.CurrentUserId
import com.knk.manyak.global.security.requireUser
import com.knk.manyak.auth.service.UserWithdrawalService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/**
 * 회원 탈퇴 API(KNK-1019). 같은 `/users/me` 아래의 내 스토리·내 채팅 목록은 story의 `MyStoryController`, chat의 `MyChatController`에 있다.
 */
@Tag(name = "Users", description = "회원 API")
@SecurityRequirement(name = "bearerAuth") // 인증 필수(스킴은 OpenApiConfig.SECURITY_SCHEME_NAME).
@RestController
@RequestMapping("/api/v1/users/me")
class UserWithdrawalController(
    private val userWithdrawalService: UserWithdrawalService,
) {

    @Operation(
        summary = "회원 탈퇴",
        description = "계정을 soft delete(DELETED)로 전환하고 닉네임 익명화·프로필 이미지 제거·소셜 연결 삭제·refresh 전체 폐기를 수행합니다. " +
            "소유 스토리는 공개 상태가 유지되며 작성자는 익명화된 닉네임으로 표시됩니다. " +
            "탈퇴 즉시 잔여 access 토큰은 전면 무효화되므로 재탈퇴를 포함한 이후 요청은 401입니다. " +
            "본문은 선택입니다. Apple 연동 회원이 appleAuthorizationCode를 보내면 탈퇴 커밋 뒤 비동기로 Apple 토큰을 철회하며, " +
            "철회 결과는 응답에 드러나지 않습니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "204",
                description = "탈퇴 완료",
                content = [Content(schema = Schema(hidden = true))],
            ),
            ApiResponse(
                responseCode = "401",
                description = "인증 실패(토큰 없음·만료·위조) 또는 사용자 없음",
                content = [Content(schema = Schema(hidden = true))],
            ),
        ],
    )
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @DeleteMapping
    fun withdraw(
        @CurrentUserId userId: Long?,
        @RequestBody(required = false) request: UserWithdrawalRequest?,
    ) {
        userWithdrawalService.withdraw(requireUser(userId), request?.appleAuthorizationCode)
    }
}

@Schema(description = "회원 탈퇴 요청. 본문은 선택이며 없으면 Apple 토큰을 철회하지 않는다.")
data class UserWithdrawalRequest(
    @field:Schema(
        description = "탈퇴 직전에 Apple 로그인으로 새로 받은 authorizationCode. Apple 연동 회원의 토큰 철회에 쓰고 저장하지 않는다. " +
            "Apple 연동이 없으면 무시하며 철회 실패는 응답에 드러나지 않는다.",
        nullable = true,
    )
    val appleAuthorizationCode: String? = null,
) {
    // 인가 코드가 로그나 예외 메시지에 찍히지 않게 data class 기본 toString을 덮는다.
    override fun toString(): String = "UserWithdrawalRequest(appleAuthorizationCode=${if (appleAuthorizationCode == null) "null" else "***"})"
}
