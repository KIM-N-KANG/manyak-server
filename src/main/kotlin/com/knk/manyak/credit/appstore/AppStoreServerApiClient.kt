package com.knk.manyak.credit.appstore

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode
import java.security.KeyFactory
import java.security.interfaces.ECPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date

/**
 * App Store Server API 호출(4-1-23, 5-1-4). 요청마다 인앱 구매 키로 서명한 ES256 JWT를 새로 만든다.
 * 실패는 원인과 응답 본문 없이 [AppStoreApiException] 하나로 바꾼다. 원본 예외와 본문에 토큰이나 키 정보가 섞일 수 있다.
 * [privateKey]가 없으면(미설정) 호출하지 않고 실패한다.
 */
class AppStoreServerApiClient(
    baseUrl: String,
    private val keyId: String,
    private val issuerId: String,
    private val bundleId: String,
    private val privateKey: ECPrivateKey?,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val rest = RestClient.builder().baseUrl(baseUrl)
        .requestFactory(SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(Duration.ofSeconds(5))
            setReadTimeout(Duration.ofSeconds(10))
        }).build()

    /** 받지 못한 알림(`onlyFailures`)의 서명된 알림을 [start]부터 [end]까지 마지막 페이지까지 읽는다. */
    fun notificationHistory(start: Instant, end: Instant): List<String> {
        val key = privateKey ?: throw AppStoreApiException()
        val body = mapOf("startDate" to start.toEpochMilli(), "endDate" to end.toEpochMilli(), "onlyFailures" to true)
        val payloads = mutableListOf<String>()
        var paginationToken: String? = null
        do {
            val page = try {
                rest.post()
                    .uri { builder ->
                        builder.path(HISTORY_PATH).apply { paginationToken?.let { queryParam("paginationToken", "{token}") } }
                            .build(mapOf("token" to paginationToken))
                    }
                    .header("Authorization", "Bearer ${token(key)}")
                    .contentType(MediaType.APPLICATION_JSON).body(body)
                    .retrieve().body(JsonNode::class.java)
            } catch (_: Exception) {
                throw AppStoreApiException()
            }
            val history = page?.path("notificationHistory")?.takeIf { it.isArray } ?: throw AppStoreApiException()
            history.forEach { item -> item.path("signedPayload").takeIf { it.isString }?.let { payloads += it.stringValue() } }
            paginationToken = page.path("paginationToken").takeIf { it.isString }?.stringValue()
        } while (page.path("hasMore").booleanValue() && paginationToken != null)
        return payloads
    }

    private fun token(key: ECPrivateKey): String {
        val now = clock.instant()
        return SignedJWT(
            JWSHeader.Builder(JWSAlgorithm.ES256).keyID(keyId).type(JOSEObjectType.JWT).build(),
            JWTClaimsSet.Builder().issuer(issuerId).issueTime(Date.from(now)).expirationTime(Date.from(now.plus(TOKEN_TTL)))
                .audience(AUDIENCE).claim("bid", bundleId).build(),
        ).apply { sign(ECDSASigner(key)) }.serialize()
    }

    companion object {
        const val PRODUCTION_URL = "https://api.storekit.apple.com"
        const val SANDBOX_URL = "https://api.storekit-sandbox.apple.com"
        private const val HISTORY_PATH = "/inApps/v1/notifications/history"
        private const val AUDIENCE = "appstoreconnect-v1"
        private val TOKEN_TTL = Duration.ofMinutes(5)
    }
}

/** App Store Server API 호출 실패. 원인을 싣지 않는다. */
class AppStoreApiException : RuntimeException("App Store Server API 호출 실패")

private val PEM_ARMOR = Regex("-----(BEGIN|END) [A-Z ]+-----")
private val WHITESPACE = Regex("\\s")

/** 머리줄, 꼬리줄, 줄바꿈, `\n` 표기를 걷어 낸 PKCS#8 EC 키. 오류 메시지와 원인에 키 값이 섞이지 않게 원인을 버린다. */
internal fun parseAppStorePrivateKey(raw: String): ECPrivateKey = try {
    val der = Base64.getDecoder().decode(raw.replace("\\n", "").replace(PEM_ARMOR, "").replace(WHITESPACE, ""))
    KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der)) as ECPrivateKey
} catch (_: Exception) {
    throw IllegalArgumentException("MANYAK_APP_STORE_API_PRIVATE_KEY를 PKCS#8 EC 개인 키로 읽을 수 없습니다.")
}
