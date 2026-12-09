package com.knk.manyak.credit.google

/** Google Play Developer API의 구매 조회, 소비, 무효 구매 목록. 실패는 아래 두 예외로만 구분해 던진다. */
interface GooglePlayClient {
    /** `purchases.products.get`. Google Play가 모르는 토큰이나 상품이면 [GooglePlayVerificationException]. */
    fun getProductPurchase(packageName: String, productId: String, token: String): GooglePlayProductPurchase

    /** `purchases.products.consume`. 소비는 확인 처리를 겸한다. */
    fun consume(packageName: String, productId: String, token: String)

    /** `purchases.voidedpurchases.list`를 일회성 상품 종류로 마지막 페이지까지 읽는다. */
    fun listVoidedPurchases(packageName: String, startTimeMillis: Long): List<GooglePlayVoidedPurchase>
}

// 토큰이 든 객체는 data class로 두지 않는다. 자동 toString이 원문을 로그에 남길 수 있다.
class GooglePlayProductPurchase(
    val purchaseState: Int,
    val consumptionState: Int?,
    val productId: String?,
    val quantity: Int?,
    val purchaseType: Int?,
    val obfuscatedExternalAccountId: String?,
    /** 구매 국가(ISO 3166-1 alpha-2). Slack 알림에만 쓰고 주문에 저장하지 않는다(PAYMENT 5-4-7). */
    val regionCode: String? = null,
)

class GooglePlayVoidedPurchase(
    val purchaseToken: String,
    val voidedTimeMillis: Long?,
)

/** Google Play가 토큰이나 상품을 모른다고 응답함(400). 원인과 원문을 담지 않는다. */
class GooglePlayVerificationException : RuntimeException("Google Play 구매 검증 실패")

/** 시간 초과, 인증 실패, 5xx, 해석할 수 없는 응답(502). 주소와 응답에 토큰이 있어 원인을 담지 않는다. */
class GooglePlayUnavailableException : RuntimeException("Google Play 연동 실패")
