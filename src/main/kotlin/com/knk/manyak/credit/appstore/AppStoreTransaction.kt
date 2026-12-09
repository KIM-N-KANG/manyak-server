package com.knk.manyak.credit.appstore

import tools.jackson.databind.JsonNode
import java.time.Instant

/** 검증된 서명된 거래(JWSTransactionDecodedPayload)에서 서버가 읽는 필드(4-2-12). */
class AppStoreTransaction(
    val transactionId: String,
    val bundleId: String?,
    val productId: String?,
    val type: String?,
    val quantity: Int?,
    val appAccountToken: String?,
    val revocationDate: Instant?,
    val environment: String?,
    /** 구매한 스토어 국가(ISO 3166-1 alpha-3). Slack 알림에만 쓴다(PAYMENT 5-4-7). */
    val storefront: String? = null,
) {
    /** App Store Sandbox 거래. 이 거래로 만든 주문은 표식을 남기고 구매 이벤트를 보내지 않는다(3-2, 5-4-9). */
    val sandbox: Boolean get() = environment.equals("Sandbox", ignoreCase = true)

    companion object {
        /** 거래 ID가 없거나 주문의 제공자 참조(255자)에 들지 않으면 null. */
        fun from(payload: JsonNode): AppStoreTransaction? {
            val transactionId = payload.text("transactionId")?.takeIf { it.isNotBlank() && it.length <= 255 } ?: return null
            val quantity = payload.path("quantity")
            val revocation = payload.path("revocationDate")
            return AppStoreTransaction(
                transactionId = transactionId,
                bundleId = payload.text("bundleId"),
                productId = payload.text("productId"),
                type = payload.text("type"),
                quantity = if (quantity.isInt) quantity.intValue() else null,
                appAccountToken = payload.text("appAccountToken"),
                revocationDate = if (revocation.isIntegralNumber) Instant.ofEpochMilli(revocation.longValue()) else null,
                environment = payload.text("environment"),
                storefront = payload.text("storefront"),
            )
        }

        private fun JsonNode.text(field: String): String? = path(field).takeIf { it.isString }?.stringValue()
    }
}
