package com.knk.manyak.credit.controller

import com.knk.manyak.credit.service.AppStoreNotificationService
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
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

@Tag(name = "Webhooks", description = "외부 결제 웹훅 API")
@RestController
class AppStoreNotificationController(private val notifications: AppStoreNotificationService) {
    @Operation(
        summary = "App Store 서버 알림 수신",
        description = "App Store Server Notifications V2. 서명을 Apple 루트 인증서로 검증한 뒤 구매 적립, 환불 회수, 환불 번복 재적립, " +
            "소비 정보 요청 기록을 처리합니다. 처리와 무시는 모두 본문 없는 200입니다. 본문은 64 KiB까지만 읽습니다.",
        requestBody = RequestBody(required = true, content = [Content(mediaType = "application/json")]),
    )
    @ApiResponses(value = [
        ApiResponse(responseCode = "200", description = "처리 또는 무시 완료"),
        ApiResponse(responseCode = "400", description = "본문 64 KiB 초과, JSON 객체가 아니거나 signedPayload가 없거나 문자열이 아님", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "401", description = "알림 또는 알림에 든 거래의 서명 검증 실패", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "500", description = "검증 뒤 처리 중 서버 오류 또는 인증서 폐기 확인 실패(Apple OCSP 응답 없음)", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "503", description = "App Store 결제 미설정", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
    ])
    @SecurityRequirements
    @PostMapping("/api/v1/webhooks/app-store")
    fun receiveAppStore(request: HttpServletRequest) = notifications.receive(readWebhookBody(request, "App Store 알림 검증 실패"))
}
