package com.knk.manyak.auth.controller

import com.knk.manyak.auth.dto.LogoutRequest
import com.knk.manyak.auth.dto.MeResponse
import com.knk.manyak.auth.dto.RefreshTokenRequest
import com.knk.manyak.auth.dto.SocialLoginRequest
import com.knk.manyak.auth.dto.TokenResponse
import com.knk.manyak.auth.dto.SocialProvider
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.link.AccountLinkService
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.auth.service.MeResponseAssembler
import com.knk.manyak.auth.social.SocialLoginService
import com.knk.manyak.auth.token.AuthTokenService
import com.knk.manyak.global.observability.RequestCorrelationFilter
import io.swagger.v3.oas.annotations.Hidden
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

@Tag(name = "Auth", description = "인증 API")
@RestController
@RequestMapping("/api/v1/auth")
class AuthController(
    private val authTokenService: AuthTokenService,
    private val userRepository: UserRepository,
    private val socialLoginService: SocialLoginService,
    private val accountLinkService: AccountLinkService,
    private val meResponseAssembler: MeResponseAssembler,
) {

    @Operation(
        summary = "Google 로그인",
        description = "Google ID 토큰을 검증해 사용자를 find-or-create하고 access+refresh 토큰을 발급합니다. " +
            "응답의 isNewUser로 신규 가입 여부를 알 수 있습니다(신규 가입 온보딩 판정 신호 — KNK-567). " +
            "초대 보상 적립은 이 API가 아니라 POST /users/me/invite/redeem에서 합니다. " +
            "토큰이 유효하지 않으면(서명·만료·issuer·audience 불일치) 401, 본문이 올바르지 않으면 400으로 응답합니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "로그인 성공(토큰 발급)",
                content = [Content(schema = Schema(implementation = TokenResponse::class))],
            ),
            ApiResponse(
                responseCode = "400",
                description = "요청 값이 올바르지 않음(idToken 누락 등)",
                content = [Content(schema = Schema(hidden = true))],
            ),
            ApiResponse(
                responseCode = "401",
                description = "유효하지 않은 Google ID 토큰",
                content = [Content(schema = Schema(hidden = true))],
            ),
        ],
    )
    @PostMapping("/login/google")
    fun loginWithGoogle(
        @Valid @RequestBody request: SocialLoginRequest,
        // 신규 가입 시 디바이스 체험 사용량을 계정으로 스냅샷하는 데 쓴다(스펙 §4-3-7 B13). 게스트 요청과 같은 헤더이며, 없으면 스냅샷 생략.
        @RequestHeader(value = RequestCorrelationFilter.HEADER_DEVICE_ID, required = false) deviceId: String?,
    ): TokenResponse = socialLoginService.login(SocialProvider.GOOGLE, request.idToken, deviceId)

    @Operation(
        summary = "Kakao 로그인",
        description = "Kakao OIDC ID 토큰을 검증해 사용자를 find-or-create하고 access+refresh 토큰을 발급합니다. " +
            "요청·응답 계약은 Google 로그인과 동일합니다(검증 파라미터만 다름). " +
            "Kakao 계정과 Google 계정은 합쳐지지 않고 별개 계정입니다(계정 통합 미도입 — 스펙 §4-5). " +
            "토큰이 유효하지 않으면(서명·만료·issuer·audience 불일치) 401, 본문이 올바르지 않으면 400으로 응답합니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "로그인 성공(토큰 발급)",
                content = [Content(schema = Schema(implementation = TokenResponse::class))],
            ),
            ApiResponse(
                responseCode = "400",
                description = "요청 값이 올바르지 않음(idToken 누락 등)",
                content = [Content(schema = Schema(hidden = true))],
            ),
            ApiResponse(
                responseCode = "401",
                description = "유효하지 않은 Kakao ID 토큰",
                content = [Content(schema = Schema(hidden = true))],
            ),
        ],
    )
    @PostMapping("/login/kakao")
    fun loginWithKakao(
        @Valid @RequestBody request: SocialLoginRequest,
        @RequestHeader(value = RequestCorrelationFilter.HEADER_DEVICE_ID, required = false) deviceId: String?,
    ): TokenResponse = socialLoginService.login(SocialProvider.KAKAO, request.idToken, deviceId)

    /**
     * 호환 로그인은 Apple을 받지 않는다(ACCOUNT 4-2-4, DECISIONS 23). Apple은 동의를 확인하는 소셜 인증 경로만 연다.
     * 경로가 없으면 404나 인증 실패로 보이므로 명시적으로 400을 준다. 본문은 읽지 않는다.
     */
    @Hidden
    @PostMapping("/login/apple")
    fun loginWithApple(): TokenResponse =
        throw ResponseStatusException(HttpStatus.BAD_REQUEST, "지원하지 않는 로그인 방식입니다.")

    @Operation(
        summary = "현재 로그인 사용자 조회",
        description = "Authorization: Bearer <accessToken> 의 sub(공개 식별자)로 사용자를 조회합니다. " +
            "토큰이 없거나 만료·위조됐으면 401, 토큰의 사용자가 더 이상 존재하지 않으면 401로 응답합니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "조회 성공",
                content = [Content(schema = Schema(implementation = MeResponse::class))],
            ),
            ApiResponse(
                responseCode = "401",
                description = "인증 실패(토큰 없음·만료·위조) 또는 사용자 없음",
                content = [Content(schema = Schema(hidden = true))],
            ),
        ],
    )
    @SecurityRequirement(name = "bearerAuth") // /me만 인증 필수(login·refresh·logout은 공개). 스킴은 OpenApiConfig.SECURITY_SCHEME_NAME.
    @GetMapping("/me")
    fun me(
        @AuthenticationPrincipal jwt: Jwt,
    ): MeResponse {
        val publicId = parsePublicId(jwt.subject)
        val user = userRepository.findByPublicId(publicId)
            ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "유효하지 않은 인증입니다.")
        // 탈퇴(DELETED) 토큰은 여기 오기 전에 DeletedAccountRejectionFilter가 401로 끊는다(KNK-1019).
        // 조립은 PATCH /users/me(KNK-1147)와 공유한다 — 필드가 늘 때 두 응답이 갈리지 않도록.
        return meResponseAssembler.assemble(user)
    }

    @Operation(
        summary = "refresh 토큰 회전",
        description = "유효한 refresh 토큰으로 새 access+refresh를 발급합니다. " +
            "유예가 켜져 있고 회전 직후 유예 시간 안의 직전 토큰이면 현재 토큰이 더 회전되지 않은 경우 " +
            "같은 refresh와 새 access를 200으로 반환합니다. 무효·만료·유예 조건 밖의 재사용은 401로 응답합니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "재발급 성공",
                content = [Content(schema = Schema(implementation = TokenResponse::class))],
            ),
            ApiResponse(
                responseCode = "400",
                description = "요청 값이 올바르지 않음",
                content = [Content(schema = Schema(hidden = true))],
            ),
            ApiResponse(
                responseCode = "401",
                description = "무효·만료·유예 조건 밖의 refresh 재사용 또는 사용자 부재·탈퇴",
                content = [Content(schema = Schema(hidden = true))],
            ),
        ],
    )
    @PostMapping("/token/refresh")
    fun refresh(
        @Valid @RequestBody request: RefreshTokenRequest,
    ): TokenResponse = authTokenService.rotate(request.refreshToken)

    @Operation(
        summary = "로그아웃",
        description = "제시된 refresh 토큰을 폐기해 재발급(회전)을 막습니다(단일 기기 로그아웃). " +
            "멱등하므로 이미 폐기됐거나 발급된 적 없는 토큰도 204로 응답합니다. " +
            "access 토큰 없이 호출할 수 있으며, 자동 첨부된 만료·위조 access 헤더로는 막히지 않습니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "204",
                description = "로그아웃 처리됨(refresh 폐기). 본문 없음.",
                content = [Content(schema = Schema(hidden = true))],
            ),
            ApiResponse(
                responseCode = "400",
                description = "요청 값이 올바르지 않음",
                content = [Content(schema = Schema(hidden = true))],
            ),
        ],
    )
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PostMapping("/logout")
    fun logout(
        @Valid @RequestBody request: LogoutRequest,
    ) {
        authTokenService.logout(request.refreshToken)
    }

    /** sub(공개 식별자)를 UUID로 파싱한다. 형식이 깨졌으면(토큰은 유효했어도) 401로 본다. */
    private fun parsePublicId(subject: String?): UUID {
        if (subject == null) throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "유효하지 않은 인증입니다.")
        return try {
            UUID.fromString(subject)
        } catch (_: IllegalArgumentException) {
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "유효하지 않은 인증입니다.")
        }
    }
}
