package com.knk.manyak.auth.social

import com.knk.manyak.global.observability.StructuredLogger
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Apple 토큰 철회(KNK-2363, ACCOUNT 4-1-14 "Apple 토큰 철회", 5-4-8, 5-5-7).
 *
 * Apple 토큰 엔드포인트는 JDK 내장 HTTP 서버로 대체한다(ACCOUNT 5-5-1). 서명 키는 테스트마다 JVM에서 만든다
 * (PEM 개인 키를 저장소에 두지 않는다).
 */
class AppleTokenRevokerTests {
    private val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val pkcs8Base64 = Base64.getEncoder().encodeToString(keyPair.private.encoded)
    private val pem = "-----BEGIN PRIVATE KEY-----\n${pkcs8Base64.chunked(64).joinToString("\n")}\n-----END PRIVATE KEY-----"

    private val requests = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
    /** Apple 교환 응답의 `id_token`. 서버는 서명을 다시 검증하지 않으므로 아무 키로 서명해도 된다. */
    private fun idToken(sub: String = APPLE_SUB, aud: String = CLIENT_ID): String =
        SignedJWT(JWSHeader(JWSAlgorithm.ES256), JWTClaimsSet.Builder().issuer("https://appleid.apple.com").subject(sub).audience(aud).build())
            .apply { sign(ECDSASigner(keyPair.private as ECPrivateKey)) }.serialize()

    private fun tokenResponse(idToken: String? = idToken()) =
        200 to ("""{"access_token":"apple-access","refresh_token":"apple-refresh-secret","token_type":"Bearer"""" +
            (idToken?.let { ""","id_token":"$it"""" } ?: "") + "}")

    private val responses = mutableMapOf<String, Pair<Int, String>>(
        "/auth/token" to tokenResponse(),
        "/auth/revoke" to (200 to ""),
    )
    private var delayMillis = 0L
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        for (path in listOf("/auth/token", "/auth/revoke")) {
            createContext(path) { exchange ->
                val form = exchange.requestBody.readAllBytes().decodeToString().split("&").filter { it.isNotEmpty() }
                    .associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8) }
                requests += path to form
                if (delayMillis > 0) Thread.sleep(delayMillis)
                val (status, body) = responses.getValue(path)
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
        }
        start()
    }

    private val logs = CopyOnWriteArrayList<Triple<String, String, Map<String, Any?>>>()
    private val logger = object : StructuredLogger() {
        override fun event(eventName: String, fields: Map<String, Any?>) { logs += Triple("INFO", eventName, fields) }
        override fun warn(eventName: String, fields: Map<String, Any?>) { logs += Triple("WARN", eventName, fields) }
    }

    @AfterEach fun stop() = server.stop(0)

    private fun properties(privateKey: String = pem, teamId: String = TEAM_ID) =
        AppleAuthProperties(clientIds = listOf(CLIENT_ID, "web.manyak"), teamId = teamId, keyId = KEY_ID, privateKey = privateKey)

    private fun revoker(properties: AppleAuthProperties = properties(), readTimeout: Duration = Duration.ofSeconds(5)) =
        AppleTokenRevoker(properties, logger, "http://127.0.0.1:${server.address.port}", Duration.ofSeconds(3), readTimeout)

    private fun singleLog(): Triple<String, String, Map<String, Any?>> = logs.single().also {
        assertThat(it.second).isEqualTo("apple_token_revocation")
        // 코드, 토큰, 클라이언트 비밀은 어떤 결과에서도 로그에 남기지 않는다(ACCOUNT 5-4-8).
        assertThat(it.third.toString()).doesNotContain(CODE, "apple-refresh-secret", "apple-access", "eyJ")
        assertThat(it.third.keys).isSubsetOf("user_public_id", "result", "error")
        assertThat(it.third["user_public_id"]).isEqualTo(USER)
    }

    @Test
    fun `코드를 교환한 뒤 받은 갱신 토큰을 철회하고 INFO 한 줄을 남긴다`() {
        revoker().revoke(USER, CODE, APPLE_SUB)

        assertThat(requests.map { it.first }).containsExactly("/auth/token", "/auth/revoke")
        val (_, exchange) = requests[0]
        assertThat(exchange).containsEntry("grant_type", "authorization_code").containsEntry("code", CODE)
            .containsEntry("client_id", CLIENT_ID)
        val (_, revoke) = requests[1]
        assertThat(revoke).containsEntry("token", "apple-refresh-secret").containsEntry("token_type_hint", "refresh_token")
            .containsEntry("client_id", CLIENT_ID)
        assertThat(revoke["client_secret"]).isNotBlank()

        // 클라이언트 비밀: ES256, kid=키 ID, iss=팀 ID, sub=client ID 첫 값, aud=Apple, exp=iat+5분(ACCOUNT 4-1-14)
        val secret = SignedJWT.parse(exchange.getValue("client_secret"))
        assertThat(secret.verify(ECDSAVerifier(keyPair.public as ECPublicKey))).isTrue()
        assertThat(secret.header.algorithm).isEqualTo(JWSAlgorithm.ES256)
        assertThat(secret.header.keyID).isEqualTo(KEY_ID)
        val claims = secret.jwtClaimsSet
        assertThat(claims.issuer).isEqualTo(TEAM_ID)
        assertThat(claims.subject).isEqualTo(CLIENT_ID)
        assertThat(claims.audience).containsExactly("https://appleid.apple.com")
        assertThat(Duration.between(claims.issueTime.toInstant(), claims.expirationTime.toInstant())).isEqualTo(Duration.ofMinutes(5))

        val log = singleLog()
        assertThat(log.first).isEqualTo("INFO")
        assertThat(log.third["result"]).isEqualTo("revoked")
    }

    @Test
    fun `개인 키는 머리줄 없는 본문이나 역슬래시 n 표기여도 읽는다`() {
        revoker(properties(privateKey = pkcs8Base64)).revoke(USER, CODE, APPLE_SUB)
        revoker(properties(privateKey = pem.replace("\n", "\\n"))).revoke(USER, CODE, APPLE_SUB)

        assertThat(logs.map { it.third["result"] }).containsExactly("revoked", "revoked")
    }

    @Test
    fun `코드가 없으면 Apple을 호출하지 않고 WARN을 남긴다`() {
        revoker().revoke(USER, null, APPLE_SUB)
        revoker().revoke(USER, " ", APPLE_SUB)

        assertThat(requests).isEmpty()
        assertThat(logs.map { it.first to it.third["result"] }).containsExactly("WARN" to "code_missing", "WARN" to "code_missing")
    }

    @Test
    fun `서명 설정이 하나라도 비면 Apple을 호출하지 않고 WARN을 남긴다`() {
        revoker(properties(teamId = "")).revoke(USER, CODE, APPLE_SUB)

        assertThat(requests).isEmpty()
        val log = singleLog()
        assertThat(log.first to log.third["result"]).isEqualTo("WARN" to "config_missing")
    }

    @Test
    fun `개인 키가 있는데 형식이 틀리면 만들 때 실패하고 메시지에 키 값이 없다`() {
        // 기동 실패의 근거(ACCOUNT 6). 빈 키는 기동하고 철회 때 config_missing이다(위 테스트).
        for (bad in listOf("not-a-key", "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----", pkcs8Base64.reversed())) {
            assertThatThrownBy { revoker(properties(privateKey = bad)) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageNotContaining(bad)
                .hasNoCause()
        }
        assertThat(requests).isEmpty()
    }

    @Test
    fun `개인 키가 비어 있으면 만들 수 있고 철회 때 config_missing이다`() {
        revoker(properties(privateKey = "")).revoke(USER, CODE, APPLE_SUB)

        assertThat(requests).isEmpty()
        assertThat(singleLog().third["result"]).isEqualTo("config_missing")
    }

    // ---- 철회 신원 대조(ACCOUNT 4-1-14 "신원 대조", 5-5-7) ----

    @Test
    fun `다른 Apple 계정의 코드면 철회하지 않고 subject_mismatch다`() {
        responses["/auth/token"] = tokenResponse(idToken(sub = "someone-else"))

        revoker().revoke(USER, CODE, APPLE_SUB)

        assertThat(requests.map { it.first }).containsExactly("/auth/token")
        val log = singleLog()
        assertThat(log.first to log.third["result"]).isEqualTo("WARN" to "subject_mismatch")
    }

    @Test
    fun `id_token의 aud에 교환한 client ID가 없으면 철회하지 않고 subject_mismatch다`() {
        responses["/auth/token"] = tokenResponse(idToken(aud = "web.manyak"))

        revoker().revoke(USER, CODE, APPLE_SUB)

        assertThat(requests.map { it.first }).containsExactly("/auth/token")
        assertThat(singleLog().third["result"]).isEqualTo("subject_mismatch")
    }

    @Test
    fun `교환 응답에 id_token이 없거나 읽을 수 없으면 철회하지 않고 exchange_failed다`() {
        for (token in listOf(null, "not-a-jwt")) {
            requests.clear(); logs.clear()
            responses["/auth/token"] = tokenResponse(token)

            revoker().revoke(USER, CODE, APPLE_SUB)

            assertThat(requests.map { it.first }).containsExactly("/auth/token")
            assertThat(singleLog().third["result"]).isEqualTo("exchange_failed")
        }
    }

    // ---- 철회 실행기(ACCOUNT 5-3-5, 5-5-7) ----

    @Test
    fun `실행기가 거절하면 철회하지 않고 queue_full WARN을 남긴다`() {
        val listener = AppleTokenRevocationListener(revoker()) { throw org.springframework.core.task.TaskRejectedException("full") }

        listener.onRevocationRequested(com.knk.manyak.auth.event.AppleTokenRevocationRequested(USER, CODE, APPLE_SUB))

        assertThat(requests).isEmpty()
        val log = singleLog()
        assertThat(log.first to log.third["result"]).isEqualTo("WARN" to "queue_full")
    }

    @Test
    fun `철회 실행기는 스레드 2개와 대기열 100건이며 차면 거절한다`() {
        val executor = com.knk.manyak.auth.config.AuthConfig().appleRevocationExecutor()
            as org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
        try {
            assertThat(executor.corePoolSize).isEqualTo(2)
            assertThat(executor.maxPoolSize).isEqualTo(2)
            assertThat(executor.queueCapacity).isEqualTo(100)
            val gate = java.util.concurrent.CountDownLatch(1)
            repeat(102) { executor.execute { gate.await() } }
            assertThatThrownBy { executor.execute {} }.isInstanceOf(java.util.concurrent.RejectedExecutionException::class.java)
            gate.countDown()
        } finally {
            executor.shutdown()
        }
    }

    @Test
    fun `교환이 오류 응답이면 철회하지 않고 Apple error 값만 WARN으로 남긴다`() {
        responses["/auth/token"] = 400 to """{"error":"invalid_grant","error_description":"code $CODE expired"}"""

        revoker().revoke(USER, CODE, APPLE_SUB)

        assertThat(requests.map { it.first }).containsExactly("/auth/token")
        val log = singleLog()
        assertThat(log.first).isEqualTo("WARN")
        assertThat(log.third).containsEntry("result", "exchange_failed").containsEntry("error", "invalid_grant")
    }

    @Test
    fun `교환 응답에 갱신 토큰이 없으면 교환 실패다`() {
        responses["/auth/token"] = 200 to """{"access_token":"apple-access","token_type":"Bearer"}"""

        revoker().revoke(USER, CODE, APPLE_SUB)

        assertThat(requests.map { it.first }).containsExactly("/auth/token")
        assertThat(singleLog().third["result"]).isEqualTo("exchange_failed")
    }

    @Test
    fun `철회가 오류 응답이면 WARN으로 남기고 재시도하지 않는다`() {
        responses["/auth/revoke"] = 400 to """{"error":"invalid_client"}"""

        revoker().revoke(USER, CODE, APPLE_SUB)

        assertThat(requests.map { it.first }).containsExactly("/auth/token", "/auth/revoke")
        val log = singleLog()
        assertThat(log.first).isEqualTo("WARN")
        assertThat(log.third).containsEntry("result", "revoke_failed").containsEntry("error", "invalid_client")
    }

    @Test
    fun `응답 시간 한도를 넘으면 교환 실패로 보고 재시도하지 않는다`() {
        delayMillis = 1_500

        revoker(readTimeout = Duration.ofMillis(300)).revoke(USER, CODE, APPLE_SUB)

        assertThat(requests.map { it.first }).containsExactly("/auth/token")
        val log = singleLog()
        assertThat(log.first to log.third["result"]).isEqualTo("WARN" to "exchange_failed")
        assertThat(log.third).doesNotContainKey("error")
    }

    @Test
    fun `운영 시간 한도는 연결 3초, 응답 5초다`() {
        assertThat(AppleTokenRevoker.CONNECT_TIMEOUT).isEqualTo(Duration.ofSeconds(3))
        assertThat(AppleTokenRevoker.READ_TIMEOUT).isEqualTo(Duration.ofSeconds(5))
        assertThat(AppleTokenRevoker.APPLE_BASE_URL).isEqualTo("https://appleid.apple.com")
    }

    private companion object {
        const val USER = "11111111-2222-3333-4444-555555555555"
        const val CODE = "apple-authorization-code-secret"
        const val CLIENT_ID = "app.manyak"
        const val TEAM_ID = "TEAM123456"
        const val KEY_ID = "KEY1234567"
        const val APPLE_SUB = "001234.apple-sub.0001"
    }
}
