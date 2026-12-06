package com.knk.manyak.credit.controller

import com.knk.manyak.credit.dto.AppStorePurchaseRequest
import com.knk.manyak.credit.dto.AppStorePurchaseResponse
import com.knk.manyak.credit.dto.CreateCreditOrderRequest
import com.knk.manyak.credit.dto.CreateCreditOrderResponse
import com.knk.manyak.credit.dto.CreditOrderResponse
import com.knk.manyak.credit.dto.CreditProductsResponse
import com.knk.manyak.credit.dto.GooglePlayPurchaseRequest
import com.knk.manyak.credit.dto.GooglePlayPurchaseResponse
import com.knk.manyak.credit.service.AppStorePurchaseService
import com.knk.manyak.credit.service.CreditOrderService
import com.knk.manyak.credit.service.GooglePlayPurchaseService
import com.knk.manyak.global.error.ApiErrorResponse
import com.knk.manyak.global.security.CurrentUserId
import com.knk.manyak.global.security.requireUser
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@Tag(name = "Credits", description = "이프 API")
@RestController
class CreditOrderController(
    private val service: CreditOrderService,
    private val googlePlay: GooglePlayPurchaseService,
    private val appStore: AppStorePurchaseService,
) {
    @Operation(summary = "이프 충전 상품 목록", description = "인증 없이 설정 순서대로 상품 6종의 총량과 웹 가격을 조회합니다.")
    @GetMapping("/api/v1/credits/products")
    fun products(): CreditProductsResponse = service.products()

    @Operation(summary = "웹 이프 충전 주문 생성", description = "PENDING 주문과 그로블 결제창 URL을 반환합니다. 주문 생성만으로 이프를 적립하지 않습니다.")
    @SecurityRequirement(name = "bearerAuth")
    @ApiResponses(value = [
        ApiResponse(responseCode = "201", description = "주문 생성"),
        ApiResponse(responseCode = "400", description = "미지원 상품 또는 잘못된 요청", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "401", description = "인증 필요", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "403", description = "정지 계정", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "503", description = "상품 링크 또는 웹훅 시크릿 미설정", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
    ])
    @PostMapping("/api/v1/users/me/credits/orders")
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@CurrentUserId userId: Long?, @Valid @RequestBody request: CreateCreditOrderRequest): CreateCreditOrderResponse =
        service.create(requireUser(userId), request.productId)

    @Operation(summary = "본인 이프 충전 주문 조회", description = "결제 복귀 후 완료 여부 확인용입니다. 없는 주문과 타인 주문은 모두 404입니다.")
    @SecurityRequirement(name = "bearerAuth")
    @ApiResponses(value = [
        ApiResponse(responseCode = "200", description = "본인 주문 조회"),
        ApiResponse(responseCode = "401", description = "인증 필요", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "404", description = "주문 없음 또는 타인 주문", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
    ])
    @GetMapping("/api/v1/users/me/credits/orders/{orderId}")
    fun get(@CurrentUserId userId: Long?, @PathVariable orderId: UUID): CreditOrderResponse =
        service.get(requireUser(userId), orderId)

    @Operation(
        summary = "Google Play 이프 구매 적립",
        description = "구매 토큰으로 Google Play에 구매 상태를 조회해 완료 주문을 만들고 적립한 뒤 서버가 구매를 소비합니다. " +
            "같은 토큰의 본인 재요청은 적립 없이 같은 주문으로 응답합니다.",
    )
    @SecurityRequirement(name = "bearerAuth")
    @ApiResponses(value = [
        ApiResponse(responseCode = "200", description = "적립 또는 같은 토큰의 본인 재요청"),
        ApiResponse(responseCode = "400", description = "필드 검증 실패, 없는 상품, 구매 검증 실패, 다른 주문에 쓰인 토큰", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "401", description = "인증 필요", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "403", description = "정지 계정", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "502", description = "Google Play 조회 실패", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "503", description = "Google Play 결제 미설정", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
    ])
    @PostMapping("/api/v1/users/me/credits/purchases/google-play")
    fun purchaseGooglePlay(@CurrentUserId userId: Long?, @Valid @RequestBody request: GooglePlayPurchaseRequest): GooglePlayPurchaseResponse =
        googlePlay.purchase(requireUser(userId), request.productId, request.purchaseToken)

    @Operation(
        summary = "App Store 이프 구매 적립",
        description = "StoreKit의 서명된 거래를 Apple 루트 인증서로 검증해 완료 주문을 만들고 적립합니다. App Store를 호출하지 않습니다. " +
            "같은 거래의 본인 재요청과 구매 알림이 먼저 만든 주문, 환불된 주문은 적립 없이 같은 주문으로 응답합니다.",
    )
    @SecurityRequirement(name = "bearerAuth")
    @ApiResponses(value = [
        ApiResponse(responseCode = "200", description = "적립 또는 같은 거래의 본인 재요청"),
        ApiResponse(responseCode = "400", description = "필드 검증 실패, 서명 검증 실패, 거래 판정 불일치, 다른 회원의 주문에 쓰인 거래", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "401", description = "인증 필요", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "403", description = "정지 계정", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "502", description = "Apple OCSP에 닿지 못해 인증서 폐기 여부를 확인하지 못함. 주문 없음, 같은 거래로 다시 보냄", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "503", description = "App Store 결제 미설정", content = [Content(mediaType = "application/json", schema = Schema(implementation = ApiErrorResponse::class))]),
    ])
    @PostMapping("/api/v1/users/me/credits/purchases/app-store")
    fun purchaseAppStore(@CurrentUserId userId: Long?, @Valid @RequestBody request: AppStorePurchaseRequest): AppStorePurchaseResponse =
        appStore.purchase(requireUser(userId), request.signedTransaction)
}
