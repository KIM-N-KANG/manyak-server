package com.knk.manyak.credit.appstore

import com.knk.manyak.support.loopbackUrl
import com.knk.manyak.support.startOnLoopback
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jwt.SignedJWT
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** PAYMENT 5-5-10 "알림 이력 요청", "알림 이력 페이지"와 조회 실패(5-3-3). 키는 실행 중에 만든다. */
class AppStoreServerApiClientTests {
    private val server = MockWebServer().startOnLoopback()
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val now = Instant.parse("2026-12-07T03:00:00Z")
    private val client = AppStoreServerApiClient(
        server.loopbackUrl(""), "KEY123", "issuer-uuid", "app.manyak.test.ios", keys.private as ECPrivateKey,
        Clock.fixed(now, ZoneOffset.UTC),
    )
    private val mapper = JsonMapper()
    private val start = now.minus(Duration.ofDays(29))

    @AfterEach fun stop() = server.shutdown()

    @Test fun `알림 이력은 받지 못한 알림만 구간으로 조회하고 요청마다 ES256 JWT를 붙인다`() {
        server.enqueue(json("""{"notificationHistory":[{"signedPayload":"payload-1","sendAttempts":[]}],"hasMore":false}"""))

        val payloads = client.notificationHistory(start, now)

        assertThat(payloads).containsExactly("payload-1")
        val request = server.takeRequest()
        assertThat(request.method).isEqualTo("POST")
        assertThat(request.path).isEqualTo("/inApps/v1/notifications/history")
        val body = mapper.readTree(request.body.readUtf8())
        assertThat(body["startDate"].longValue()).isEqualTo(start.toEpochMilli())
        assertThat(body["endDate"].longValue()).isEqualTo(now.toEpochMilli())
        assertThat(body["onlyFailures"].booleanValue()).isTrue()
        val jwt = SignedJWT.parse(request.getHeader("Authorization")!!.removePrefix("Bearer "))
        assertThat(jwt.verify(ECDSAVerifier(keys.public as ECPublicKey))).isTrue()
        assertThat(jwt.header.algorithm).isEqualTo(JWSAlgorithm.ES256)
        assertThat(jwt.header.keyID).isEqualTo("KEY123")
        assertThat(jwt.header.type).isEqualTo(JOSEObjectType.JWT)
        val claims = jwt.jwtClaimsSet
        assertThat(claims.issuer).isEqualTo("issuer-uuid")
        assertThat(claims.audience).containsExactly("appstoreconnect-v1")
        assertThat(claims.getStringClaim("bid")).isEqualTo("app.manyak.test.ios")
        assertThat(claims.issueTime.toInstant()).isEqualTo(now)
        assertThat(claims.expirationTime.toInstant()).isEqualTo(now.plusSeconds(300))
    }

    @Test fun `hasMore이면 paginationToken으로 같은 본문을 다시 보내 두 페이지를 모두 돌려준다`() {
        server.enqueue(json("""{"notificationHistory":[{"signedPayload":"page-1"}],"hasMore":true,"paginationToken":"token/1+="}"""))
        server.enqueue(json("""{"notificationHistory":[{"signedPayload":"page-2"}],"hasMore":false}"""))

        assertThat(client.notificationHistory(start, now)).containsExactly("page-1", "page-2")

        val first = server.takeRequest()
        val second = server.takeRequest()
        assertThat(second.requestUrl!!.queryParameter("paginationToken")).isEqualTo("token/1+=")
        assertThat(second.requestUrl!!.encodedPath).isEqualTo("/inApps/v1/notifications/history")
        assertThat(second.body.readUtf8()).isEqualTo(first.body.readUtf8())
        assertThat(second.getHeader("Authorization")).startsWith("Bearer ")
    }

    @Test fun `인증 실패, 한도 초과, 5xx, 해석할 수 없는 응답은 응답 본문 없는 조회 실패다`() {
        val responses = listOf(
            MockResponse().setResponseCode(401).setBody("secret-body-401"),
            MockResponse().setResponseCode(429).setBody("secret-body-429"),
            MockResponse().setResponseCode(500).setBody("secret-body-500"),
            json("secret-body-not-json"),
            json("""{"hasMore":false,"secret":"secret-body-missing"}"""),
        )
        for (response in responses) {
            server.enqueue(response)
            assertThatThrownBy { client.notificationHistory(start, now) }
                .isInstanceOf(AppStoreApiException::class.java)
                .hasNoCause()
                .satisfies({ assertThat(it.toString()).doesNotContain("secret-body") })
        }
    }

    @Test fun `개인 키가 없으면 호출하지 않고 조회 실패다`() {
        val unconfigured = AppStoreServerApiClient(server.loopbackUrl(""), "KEY123", "issuer-uuid", "app.manyak.test.ios", null)

        assertThatThrownBy { unconfigured.notificationHistory(start, now) }.isInstanceOf(AppStoreApiException::class.java)
        assertThat(server.requestCount).isZero()
    }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
}
