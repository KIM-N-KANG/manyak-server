package com.knk.manyak.credit.controller

import com.knk.manyak.credit.service.GooglePlayNotificationService
import com.knk.manyak.global.error.ApiErrorResponse
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.parameters.RequestBody
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirements
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpHeaders
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

@Tag(name = "Webhooks", description = "외부 결제 웹훅 API")
@RestController
class GooglePlayNotificationController(private val notifications: GooglePlayNotificationService) {
    @Operation(
        summary = "Google Play 실시간 알림 수신",
        description = "Pub/Sub 푸시로 오는 Google Play 실시간 개발자 알림. Authorization의 OIDC 토큰을 Google 공개 키로 검증한 뒤 " +
            "주문 없는 일회성 상품 구매를 계정 식별값의 회원에게 적립하고, 일회성 상품 전체 환불의 주문을 회수합니다. 처리와 무시는 모두 본문 없는 200입니다. 본문은 64 KiB까지만 읽습니다.",
        requestBody = RequestBody(required = true, content = [Content(mediaType = "application/json")]),
    )
    @ApiResponses(value = [
        ApiResponse(responseCode = "200", description = "처리 또는 무시 완료"),
        ApiResponse(responseCode = "400", description = "본문 64 KiB 초과, JSON 객체가 아니거나 message.data가 없거나 문자열이 아님", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "401", description = "OIDC 토큰이 없거나 검증 실패", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "500", description = "검증 뒤 처리 중 서버 오류 또는 구매 알림의 Google Play 구매 조회 실패", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "503", description = "Google Play 결제 또는 실시간 알림 미설정", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
    ])
    @SecurityRequirements
    @PostMapping("/api/v1/webhooks/google-play")
    fun receiveGooglePlay(request: HttpServletRequest) =
        notifications.receive(request.getHeader(HttpHeaders.AUTHORIZATION), readWebhookBody(request, "Google Play 알림 검증 실패"))
}
