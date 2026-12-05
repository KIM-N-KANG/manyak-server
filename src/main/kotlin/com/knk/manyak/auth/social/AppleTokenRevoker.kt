package com.knk.manyak.auth.social

import com.knk.manyak.auth.event.AppleTokenRevocationRequested
import com.knk.manyak.global.observability.StructuredLogger
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import com.knk.manyak.auth.config.AuthConfig
import com.nimbusds.jwt.JWTParser
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.security.KeyFactory
import java.security.interfaces.ECPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * Apple 토큰 엔드포인트 호출과 탈퇴 때 철회(KNK-2363, ACCOUNT 4-1-5 "Apple 갱신 토큰 저장", 4-1-14 "Apple 토큰 철회", DECISIONS 23).
 *
 * 로그인 때 저장한 갱신 토큰이 있으면 바로 `/auth/revoke`로 철회하고, 없으면 인가 코드를 `/auth/token`에서 갱신 토큰으로
 * 바꿔 철회한다. 교환은 로그인 뒤 저장([AppleRefreshTokenStorer])도 같이 쓴다. 재시도하지 않고 어떤 실패도 던지지 않는다.
 * 교환 응답 `id_token`의 `sub`가 탈퇴한 회원의 Apple 식별자와 같고 `aud`에 client ID가 있을 때만 철회한다(남의 코드로 남의
 * 토큰을 철회하지 못하게). 응답은 Apple과 직접 맺은 TLS로 받으므로 서명은 다시 검증하지 않고 클레임만 읽는다.
 * 개인 키는 기동 때 읽어 형식이 틀리면 기동을 실패시킨다(ACCOUNT 6). 비어 있으면 철회 때 `config_missing`이다.
 * 탈퇴는 이미 커밋됐기 때문이다. 결과는 로그 한 줄로만 남긴다(성공 INFO, 나머지 WARN). 인가 코드, 갱신 토큰,
 * 클라이언트 비밀은 저장하지도 기록하지도 않는다(ACCOUNT 5-1-4, 5-4-8).
 */
class AppleTokenRevoker(
    private val properties: AppleAuthProperties,
    private val logger: StructuredLogger,
    baseUrl: String = APPLE_BASE_URL,
    connectTimeout: Duration = CONNECT_TIMEOUT,
    readTimeout: Duration = READ_TIMEOUT,
) {
    private val rest = RestClient.builder().baseUrl(baseUrl)
        .requestFactory(SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(connectTimeout)
            setReadTimeout(readTimeout)
        }).build()
    private val mapper = ObjectMapper()
    private val signingKey: ECPrivateKey? = properties.privateKey.takeIf { it.isNotBlank() }?.let(::parsePrivateKey)

    /** 서명 설정이 모두 있고 개인 키를 읽었는지. 저장과 철회 모두 이 조건이 필요하다. */
    val signingReady: Boolean get() = properties.signingConfigured && signingKey != null

    /**
     * 탈퇴한 회원의 Apple 토큰을 철회한다(ACCOUNT 4-1-14). [storedRefreshToken]이 있으면 교환 없이 바로 철회하고
     * (`source=stored`), 없으면 [authorizationCode]를 교환해 [appleSubject]와 대조한 뒤 철회한다(`source=code`).
     */
    fun revoke(userPublicId: String, authorizationCode: String?, appleSubject: String, storedRefreshToken: String? = null) {
        val source = if (storedRefreshToken != null) SOURCE_STORED else SOURCE_CODE
        val log = { result: String, error: String? -> revocationLog(userPublicId, source, result, error) }
        if (storedRefreshToken == null && authorizationCode.isNullOrBlank()) return log("code_missing", null)
        if (!signingReady) return log("config_missing", null)
        val refreshToken = storedRefreshToken ?: when (val exchanged = exchange(authorizationCode!!, appleSubject)) {
            is AppleTokenExchange.Exchanged -> exchanged.refreshToken
            is AppleTokenExchange.Failed -> return log(exchanged.result, exchanged.error)
        }
        val failure = revokeRefreshToken(refreshToken)
        if (failure != null) return log("revoke_failed", failure.error)
        log("revoked", null)
    }

    /**
     * 인가 코드를 교환하고 응답 `id_token`의 `sub`와 `aud`를 대조한다(ACCOUNT 4-1-5, 4-1-14 "신원 대조").
     * 서명은 다시 검증하지 않는다. 응답은 Apple과 직접 맺은 TLS로 받는다. 호출 전에 [signingReady]를 확인한다.
     */
    fun exchange(authorizationCode: String, appleSubject: String): AppleTokenExchange {
        val clientId = properties.clientIds.first()
        val body: JsonNode? = try {
            post("/auth/token", "grant_type" to "authorization_code", "code" to authorizationCode,
                "client_id" to clientId, "client_secret" to clientSecret(clientId, checkNotNull(signingKey)))
                .body(JsonNode::class.java)
        } catch (e: Exception) {
            return AppleTokenExchange.Failed("exchange_failed", appleError(e))
        }
        val refreshToken = body?.text("refresh_token") ?: return AppleTokenExchange.Failed("exchange_failed")
        val identity = body.text("id_token")
            ?.let { runCatching { JWTParser.parse(it).jwtClaimsSet }.getOrNull() }
            ?: return AppleTokenExchange.Failed("exchange_failed")
        if (identity.subject != appleSubject || clientId !in identity.audience.orEmpty()) {
            return AppleTokenExchange.Failed("subject_mismatch")
        }
        return AppleTokenExchange.Exchanged(refreshToken)
    }

    /** 갱신 토큰을 철회한다. 성공이면 null, 실패면 Apple 오류 값을 담은 실패다. 재시도하지 않는다. */
    fun revokeRefreshToken(refreshToken: String): AppleTokenExchange.Failed? = try {
        val clientId = properties.clientIds.first()
        post("/auth/revoke", "client_id" to clientId, "client_secret" to clientSecret(clientId, checkNotNull(signingKey)),
            "token" to refreshToken, "token_type_hint" to "refresh_token").toBodilessEntity()
        null
    } catch (e: Exception) {
        AppleTokenExchange.Failed("revoke_failed", appleError(e))
    }

    /** 철회 실행기 대기열이 차서 철회하지 못했다(ACCOUNT 5-3-5). */
    fun queueFull(userPublicId: String, source: String) = revocationLog(userPublicId, source, "queue_full", null)

    private fun revocationLog(userPublicId: String, source: String, result: String, error: String?) {
        val fields = linkedMapOf<String, Any?>("user_public_id" to userPublicId, "source" to source, "result" to result)
        if (error != null) fields["error"] = error
        if (result == "revoked") logger.event(EVENT, fields) else logger.warn(EVENT, fields)
    }

    private fun JsonNode.text(name: String): String? =
        path(name).takeIf { it.isString }?.stringValue()?.takeIf { it.isNotBlank() }

    private fun post(path: String, vararg form: Pair<String, String>): RestClient.ResponseSpec =
        rest.post().uri(path).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(LinkedMultiValueMap<String, String>().apply { form.forEach { (k, v) -> add(k, v) } })
            .retrieve()

    /** 머리줄, 꼬리줄, 줄바꿈, `\n` 표기를 걷어 낸 PKCS#8 EC 키. 오류 메시지와 원인에 키 값이 섞이지 않게 원인을 버린다. */
    private fun parsePrivateKey(raw: String): ECPrivateKey = try {
        val der = Base64.getDecoder().decode(raw.replace("\\n", "").replace(PEM_ARMOR, "").replace(WHITESPACE, ""))
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der)) as ECPrivateKey
    } catch (_: Exception) {
        throw IllegalArgumentException("MANYAK_APPLE_PRIVATE_KEY를 PKCS#8 EC 개인 키로 읽을 수 없습니다.")
    }

    /** ES256 클라이언트 비밀 JWT. */
    private fun clientSecret(clientId: String, key: ECPrivateKey): String {
        val now = Instant.now()
        val jwt = SignedJWT(
            JWSHeader.Builder(JWSAlgorithm.ES256).keyID(properties.keyId).build(),
            JWTClaimsSet.Builder().issuer(properties.teamId).subject(clientId).audience(APPLE_BASE_URL)
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plus(CLIENT_SECRET_TTL))).build(),
        )
        jwt.sign(ECDSASigner(key))
        return jwt.serialize()
    }

    /** Apple 오류 응답의 `error` 값만 꺼낸다. 형식 밖 값과 다른 필드(설명에 코드가 섞일 수 있다)는 버린다. */
    private fun appleError(e: Exception): String? {
        val body = (e as? RestClientResponseException)?.responseBodyAsString ?: return null
        return runCatching { mapper.readTree(body).path("error").stringValue() }.getOrNull()
            ?.takeIf { ERROR_VALUE.matches(it) }
    }

    companion object {
        const val APPLE_BASE_URL = "https://appleid.apple.com"
        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(3)
        val READ_TIMEOUT: Duration = Duration.ofSeconds(5)
        private val CLIENT_SECRET_TTL = Duration.ofMinutes(5)
        private const val EVENT = "apple_token_revocation"
        const val SOURCE_STORED = "stored"
        const val SOURCE_CODE = "code"
        private val PEM_ARMOR = Regex("-----(BEGIN|END) [A-Z ]+-----")
        private val WHITESPACE = Regex("\\s")
        private val ERROR_VALUE = Regex("[A-Za-z0-9_]{1,64}")
    }
}

/** 인가 코드 교환 결과. 토큰이 문자열로 찍히지 않게 `toString`을 덮는다. */
sealed interface AppleTokenExchange {
    class Exchanged(val refreshToken: String) : AppleTokenExchange {
        override fun toString(): String = "Exchanged(refreshToken=***)"
    }

    data class Failed(val result: String, val error: String? = null) : AppleTokenExchange
}

/**
 * 탈퇴 커밋 뒤 전용 실행기에서 철회한다. 탈퇴가 롤백되면 실행하지 않는다(ACCOUNT 4-1-14, 5-3-5).
 *
 * `@Async`를 쓰지 않고 직접 제출한다. 대기열이 차서 거절되면 그 예외가 커밋 뒤 콜백에서 요청까지 올라와 이미 커밋된
 * 탈퇴가 오류 응답이 되기 때문이다. 거절은 여기서 받아 `queue_full`만 남긴다.
 */
@Component
class AppleTokenRevocationListener(
    private val revoker: AppleTokenRevoker,
    @param:Qualifier(AuthConfig.APPLE_REVOCATION_EXECUTOR) private val executor: Executor,
) {
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onRevocationRequested(event: AppleTokenRevocationRequested) {
        try {
            executor.execute {
                revoker.revoke(event.userPublicId, event.authorizationCode, event.appleSubject, event.storedRefreshToken)
            }
        } catch (_: RejectedExecutionException) {
            val source = if (event.storedRefreshToken != null) AppleTokenRevoker.SOURCE_STORED else AppleTokenRevoker.SOURCE_CODE
            revoker.queueFull(event.userPublicId, source)
        }
    }
}
