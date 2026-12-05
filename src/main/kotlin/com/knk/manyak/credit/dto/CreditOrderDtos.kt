package com.knk.manyak.credit.dto

import com.knk.manyak.credit.dto.CreditOrderStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID

data class CreditProductsResponse(val items: List<CreditProductResponse>)

data class CreditProductResponse(
    val productId: String,
    val baseCredits: Long,
    val bonusCredits: Long,
    val totalCredits: Long,
    val webPriceKrw: Long,
)

data class CreateCreditOrderRequest(
    @field:NotBlank
    @field:Size(max = 32)
    val productId: String,
)

data class CreateCreditOrderResponse(
    @Schema(description = "주문 공개 식별자(UUID)")
    val orderId: UUID,
    @Schema(description = "주문 ref를 포함한 그로블 결제창 URL")
    val paymentUrl: String,
)

data class CreditOrderResponse(
    val orderId: UUID,
    val productId: String,
    val status: CreditOrderStatus,
    val totalCredits: Long,
    val createdAt: Instant,
    val completedAt: Instant?,
)

data class GooglePlayPurchaseRequest(
    @field:NotBlank
    @field:Size(max = 32)
    val productId: String,
    @field:NotBlank
    @field:Size(max = 4096)
    @Schema(description = "Google Play가 구매에 발급한 구매 토큰")
    val purchaseToken: String,
) {
    // 구매 토큰을 로그에 남기지 않는다.
    override fun toString() = "GooglePlayPurchaseRequest(productId=$productId)"
}

data class GooglePlayPurchaseResponse(
    @Schema(description = "주문 공개 식별자(UUID)")
    val orderId: UUID,
    @Schema(description = "응답 시점의 잔액. 처음 적립한 요청은 적립 뒤 잔액")
    val balance: Long,
)

data class AppStorePurchaseRequest(
    @field:NotBlank
    @field:Size(max = 16384)
    @Schema(description = "StoreKit이 돌려준 서명된 거래(JWS 문자열)")
    val signedTransaction: String,
) {
    // 서명된 거래를 로그에 남기지 않는다.
    override fun toString() = "AppStorePurchaseRequest"
}

data class AppStorePurchaseResponse(
    @Schema(description = "주문 공개 식별자(UUID)")
    val orderId: UUID,
    @Schema(description = "응답 시점의 잔액. 처음 적립한 요청은 적립 뒤 잔액")
    val balance: Long,
)
