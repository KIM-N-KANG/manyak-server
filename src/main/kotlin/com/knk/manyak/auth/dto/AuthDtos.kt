package com.knk.manyak.auth.dto

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.knk.manyak.auth.dto.UserStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank

@Schema(description = "토큰 발급/회전 응답")
data class TokenResponse(
    @field:Schema(
        description = "access 토큰(HS256 JWT). Authorization: Bearer <accessToken> 로 보낸다.",
        example = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIzZjI1MDRlMC00Zjg5LTQxZDMtOWEwYy0wMzA1ZTgyYzMzMDEifQ.signature",
    )
    val accessToken: String,

    @field:Schema(
        description = "refresh 토큰(불투명 랜덤 문자열). access 만료 시 /token/refresh 로 회전한다. 1회용이며 회전 후 유예 조건을 만족하는 재요청에만 같은 회전 결과를 반환한다.",
        example = "Qm9vdHN0cmFwUmVmcmVzaFRva2VuRXhhbXBsZVZhbHVlMTIz",
    )
    val refreshToken: String,

    @field:Schema(description = "access 토큰 만료까지 남은 시간(초)", example = "1800")
    val expiresIn: Long,

    @field:Schema(description = "토큰 타입. 항상 Bearer.", example = "Bearer")
    val tokenType: String = "Bearer",

    // springdoc 인트로스펙션(Jackson 2 빈 규약)은 is 접두를 떼고 newUser로 문서화하지만 런타임(Jackson 3
    // Kotlin 모듈)은 isNewUser로 직렬화하므로, 양쪽이 모두 읽는 JsonProperty로 와이어 필드명을 고정한다.
    @get:JsonProperty("isNewUser")
    @field:Schema(
        description = "이번 로그인으로 계정이 새로 생성됐는지(신규 가입 여부). 프론트엔드 신규 가입 온보딩" +
            "(초대 코드 입력 스텝, KNK-567)의 판정 신호다. 기존 계정 로그인과 refresh 회전은 항상 false.",
        example = "false",
    )
    val isNewUser: Boolean = false,
)

@Schema(description = "소셜 로그인 요청(Google·Kakao·Apple 공통)")
@JsonIgnoreProperties(value = ["handoffCode"])
data class SocialLoginRequest(
    @field:NotBlank
    @field:Schema(
        description = "소셜 provider에서 발급받은 OIDC ID 토큰(JWT). Apple은 identityToken. 서버가 provider 공개키로 검증한다.",
        example = "eyJhbGciOiJSUzI1NiIsImtpZCI6IjEyMyJ9.eyJpc3MiOiJodHRwczovL2FjY291bnRzLmdvb2dsZS5jb20iLCJzdWIiOiIxMTAxNjkifQ.signature",
    )
    val idToken: String,

    @field:Schema(
        description = "클라이언트가 만든 원문 nonce. Apple만 필수이며 Apple 요청에는 이 값의 SHA-256 소문자 16진을 넣는다. " +
            "다른 provider와 호환 로그인은 무시한다.",
        nullable = true,
    )
    val nonce: String? = null,

    @field:Schema(
        description = "Apple 로그인 응답의 authorizationCode(선택). 탈퇴 때 철회할 갱신 토큰을 받는 데 쓴다. " +
            "없거나 교환에 실패해도 로그인 결과는 같다. 다른 provider와 호환 로그인은 무시한다.",
        nullable = true,
    )
    val authorizationCode: String? = null,
) {
    // 증명과 코드가 로그나 예외 메시지에 찍히지 않게 data class 기본 toString을 덮는다.
    override fun toString(): String = "SocialLoginRequest(idToken=***, nonce=${nonce?.let { "***" }}, " +
        "authorizationCode=${authorizationCode?.let { "***" }})"
}

@Schema(description = "refresh 토큰 회전 요청")
data class RefreshTokenRequest(
    @field:NotBlank
    @field:Schema(
        description = "발급받은 refresh 토큰",
        example = "Qm9vdHN0cmFwUmVmcmVzaFRva2VuRXhhbXBsZVZhbHVlMTIz",
    )
    val refreshToken: String,
)

@Schema(description = "로그아웃 요청")
data class LogoutRequest(
    @field:NotBlank
    @field:Schema(
        description = "폐기할 refresh 토큰. 단일 기기 로그아웃으로 이 토큰만 폐기되어 재발급(회전)이 막힌다.",
        example = "Qm9vdHN0cmFwUmVmcmVzaFRva2VuRXhhbXBsZVZhbHVlMTIz",
    )
    val refreshToken: String,
)

@Schema(description = "현재 로그인 사용자 정보")
data class MeResponse(
    @field:Schema(description = "사용자 ID(공개 식별자)", example = "3f2504e0-4f89-41d3-9a0c-0305e82c3301")
    val id: String,

    @field:Schema(description = "닉네임", example = "manyak_user")
    val nickname: String,

    @field:Schema(description = "프로필 이미지 URL(원본 전체 해상도)", example = "https://example.com/profile.png", nullable = true)
    val profileImageUrl: String?,

    @field:Schema(
        description = "48×48 저해상도 인라인 썸네일(base64). 세션 복원 시 이미지 호스트 왕복 없이 헤더 아바타 첫 페인트용. " +
            "미배정·미생성이면 null(스펙 §4-3-5 B17).",
        nullable = true,
    )
    val profileThumbnailBase64: String?,

    @field:Schema(description = "계정 상태", example = "ACTIVE")
    val status: UserStatus,

    @field:Schema(description = "이프 잔액. 지갑이 없으면 0", example = "500")
    val creditBalance: Long,

    @field:Schema(description = "KST 자정 기준 당일 출석체크 적립 완료 여부", example = "false")
    val attendedToday: Boolean,

    @field:Schema(
        description = "연동된 소셜 provider 목록(KNK-739). 값은 소문자 고정(google·kakao·apple)이고 정렬은 google → kakao → apple로 고정한다. " +
            "연동 상태 전용 엔드포인트를 따로 두지 않고 이 필드로만 노출한다(마이 페이지가 이미 이 호출을 한다).",
        example = "[\"google\"]",
    )
    val linkedProviders: List<String>,
)
