package com.knk.manyak.credit.appstore

import com.apple.itunes.storekit.client.AppStoreServerAPIClient
import com.apple.itunes.storekit.client.BearerTokenAuthenticator
import com.apple.itunes.storekit.model.Environment
import com.apple.itunes.storekit.model.NotificationHistoryRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.security.KeyFactory
import java.security.interfaces.ECPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64

/**
 * App Store Server API 호출(4-1-23, 5-1-4). Apple 공식 [AppStoreServerAPIClient]가 인앱 구매 키로 JWT를 만들어 붙인다.
 * 실패는 원인과 응답 본문 없이 [AppStoreApiException] 하나로 바꾼다. 원본 예외와 본문에 키나 응답 내용이 섞일 수 있다.
 * [signingKey]가 없으면(미설정) 호출하지 않고 실패한다. [baseUrl]은 테스트의 목 서버 주소이고 운영은 [sandbox]로 주소를 정한다.
 */
class AppStoreServerApiClient(
    signingKey: ECPrivateKey?,
    keyId: String,
    issuerId: String,
    bundleId: String,
    sandbox: Boolean,
    baseUrl: String? = null,
) {
    private val api = signingKey?.let {
        TimeLimitedClient(
            BearerTokenAuthenticator(Base64.getEncoder().encodeToString(it.encoded), keyId, issuerId, bundleId),
            if (sandbox) Environment.SANDBOX else Environment.PRODUCTION,
            baseUrl,
        )
    }

    /** 받지 못한 알림(`onlyFailures`)의 서명된 알림을 [start]부터 [end]까지 마지막 페이지까지 읽는다. */
    fun notificationHistory(start: Instant, end: Instant): List<String> {
        val client = api ?: throw AppStoreApiException()
        val request = NotificationHistoryRequest().startDate(start.toEpochMilli()).endDate(end.toEpochMilli()).onlyFailures(true)
        val payloads = mutableListOf<String>()
        var paginationToken: String? = null
        do {
            val page = try {
                client.getNotificationHistory(paginationToken, request)
            } catch (_: Exception) {
                throw AppStoreApiException()
            }
            val history = page.notificationHistory ?: throw AppStoreApiException()
            history.mapNotNullTo(payloads) { it.signedPayload }
            paginationToken = page.paginationToken
        } while (page.hasMore == true && paginationToken != null)
        return payloads
    }

    /** 공식 클라이언트의 요청 실행부만 바꿔 시간 한도(연결 5초, 응답 10초)를 준다. */
    private class TimeLimitedClient(
        authenticator: BearerTokenAuthenticator,
        environment: Environment,
        baseUrl: String?,
    ) : AppStoreServerAPIClient(authenticator, environment) {
        private val base = baseUrl?.toHttpUrl()

        override fun getResponse(request: Request): Response {
            val target = base?.let {
                request.newBuilder().url(request.url.newBuilder().scheme(it.scheme).host(it.host).port(it.port).build()).build()
            } ?: request
            return HTTP.newCall(target).execute()
        }
    }

    private companion object {
        val HTTP: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(Duration.ofSeconds(5))
            .readTimeout(Duration.ofSeconds(10))
            .build()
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
