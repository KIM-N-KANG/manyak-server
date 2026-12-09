package com.knk.manyak.credit.google

import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException
import tools.jackson.databind.JsonNode

class RestGooglePlayClient(
    private val rest: RestClient,
    private val accessToken: () -> String,
) : GooglePlayClient {
    override fun getProductPurchase(packageName: String, productId: String, token: String): GooglePlayProductPurchase = guarded {
        val body = rest.get().uri(PRODUCT_PATH, packageName, productId, token)
            .headers { it.setBearerAuth(accessToken()) }.retrieve().body(JsonNode::class.java)
            ?: throw GooglePlayUnavailableException()
        GooglePlayProductPurchase(
            purchaseState = body.optionalInt("purchaseState") ?: throw GooglePlayUnavailableException(),
            consumptionState = body.optionalInt("consumptionState"),
            // Google 문서상 productId는 생략될 수 있다. 이때 Google이 확인한 요청 경로의 상품으로 본다.
            productId = body.optionalText("productId") ?: productId,
            quantity = body.optionalInt("quantity"),
            purchaseType = body.optionalInt("purchaseType"),
            obfuscatedExternalAccountId = body.optionalText("obfuscatedExternalAccountId"),
            regionCode = body.optionalText("regionCode"),
        )
    }

    override fun consume(packageName: String, productId: String, token: String) = guarded {
        rest.post().uri("$PRODUCT_PATH:consume", packageName, productId, token)
            .headers { it.setBearerAuth(accessToken()) }.retrieve().toBodilessEntity()
        Unit
    }

    override fun listVoidedPurchases(packageName: String, startTimeMillis: Long): List<GooglePlayVoidedPurchase> = guarded {
        val purchases = mutableListOf<GooglePlayVoidedPurchase>()
        val seen = mutableSetOf<String>()
        var page: String? = null
        do {
            val pageToken = page
            val body = rest.get().uri { builder ->
                val uri = builder.path("/androidpublisher/v3/applications/{package}/purchases/voidedpurchases")
                    .queryParam("startTime", startTimeMillis).queryParam("type", 0)
                // 페이지 토큰의 +, /, =가 쿼리 구분자로 해석되지 않게 URI 변수로 인코딩한다.
                if (pageToken != null) uri.queryParam("token", "{pageToken}").build(packageName, pageToken) else uri.build(packageName)
            }.headers { it.setBearerAuth(accessToken()) }.retrieve().body(JsonNode::class.java)
                ?: throw GooglePlayUnavailableException()
            val items = body.path("voidedPurchases")
            if (!items.isMissingNode && !items.isArray) throw GooglePlayUnavailableException()
            for (item in items) {
                val token = item.optionalText("purchaseToken")?.takeIf { it.isNotBlank() } ?: throw GooglePlayUnavailableException()
                purchases += GooglePlayVoidedPurchase(token, item.optionalText("voidedTimeMillis")?.toLongOrNull())
            }
            page = body.path("tokenPagination").optionalText("nextPageToken")?.takeIf { it.isNotBlank() }
            if (page != null && !seen.add(page)) throw GooglePlayUnavailableException()
        } while (page != null)
        purchases
    }

    private fun JsonNode.optionalInt(name: String): Int? {
        val value = path(name)
        if (value.isMissingNode || value.isNull) return null
        if (!value.isIntegralNumber || !value.canConvertToInt()) throw GooglePlayUnavailableException()
        return value.intValue()
    }

    private fun JsonNode.optionalText(name: String): String? {
        val value = path(name)
        if (value.isMissingNode || value.isNull) return null
        if (!value.isString) throw GooglePlayUnavailableException()
        return value.stringValue()
    }

    private fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (exception: RestClientResponseException) {
        // 주소와 응답 본문에 구매 토큰이 있을 수 있어 원본 예외를 전파하거나 기록하지 않는다.
        if (exception.statusCode.value() == 400 || exception.statusCode.value() == 404) throw GooglePlayVerificationException()
        throw GooglePlayUnavailableException()
    } catch (_: GooglePlayVerificationException) {
        throw GooglePlayVerificationException()
    } catch (_: Exception) {
        throw GooglePlayUnavailableException()
    }

    private companion object {
        const val PRODUCT_PATH = "/androidpublisher/v3/applications/{package}/purchases/products/{product}/tokens/{token}"
    }
}
