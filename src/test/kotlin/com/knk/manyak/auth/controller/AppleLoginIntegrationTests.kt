package com.knk.manyak.auth.controller

import com.knk.manyak.auth.dto.SocialProvider
import com.knk.manyak.auth.repository.SocialAccountRepository
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.global.observability.analytics.ServerAnalytics
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mockingDetails
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * Apple 로그인 통합 검증(KNK-2363, ACCOUNT 5-5-2 "Apple `nonce`", "Apple 로그인").
 *
 * 서명과 `nonce` 해시 대조는 [com.knk.manyak.auth.social.NimbusSocialIdTokenVerifierTest]가 본다.
 * 여기서는 가짜 검증기([FakeSocialLoginConfig])로 경로, 400 조건, 계정과 이메일 저장을 본다.
 */
class AppleLoginIntegrationTests : IntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var socials: SocialAccountRepository
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var analytics: ServerAnalytics
    private val mapper = ObjectMapper()

    @BeforeEach fun clean() {
        cleaner.cleanAll()
        redis.keys("social_consent:*").takeIf { it.isNotEmpty() }?.let(redis::delete)
    }

    private fun social(provider: String, body: String) = client.post().uri("/api/v1/auth/social/$provider")
        .contentType(MediaType.APPLICATION_JSON).body(body).exchange()

    private fun json(response: RestTestClient.ResponseSpec): JsonNode =
        mapper.readTree(response.expectBody(String::class.java).returnResult().responseBody!!)

    @Test
    fun `신규 Apple 신원은 동의 대기를 거쳐 가입하고 이메일을 저장하며 이메일 없는 재로그인은 같은 계정과 이메일을 유지한다`() {
        val pending = json(social("apple", """{"idToken":"apple-new","nonce":"raw-1"}""").expectStatus().isOk)
        assertThat(pending["status"].asText()).isEqualTo("CONSENT_REQUIRED")
        assertThat(pending["isNewUser"].asBoolean()).isTrue()

        client.post().uri("/api/v1/auth/social/complete")
            .header("X-Manyak-Consent-Token", pending["consentToken"].asText())
            .contentType(MediaType.APPLICATION_JSON).body(ALL_CONSENTS).exchange().expectStatus().isOk
        val account = socials.findAll().single()
        assertThat(account.provider).isEqualTo(SocialProvider.APPLE)
        assertThat(account.providerUserId).isEqualTo("apple-new")
        assertThat(account.email).isEqualTo("user@example.com")
        assertThat(mockingDetails(analytics).invocations.filter { it.method.name == "socialLoginSucceeded" }
            .map { it.arguments[0] to it.arguments[2] }).contains("apple" to true)

        // Apple은 이메일을 첫 로그인에만 준다. 이메일 없는 증명으로 다시 로그인해도 저장된 이메일을 지우지 않는다.
        val again = json(social("apple", """{"idToken":"${FakeSocialLoginConfig.NO_EMAIL_PREFIX}apple-new","nonce":"raw-2"}""").expectStatus().isOk)
        assertThat(again["status"].asText()).isEqualTo("COMPLETED")
        assertThat(again["token"]["isNewUser"].asBoolean()).isFalse()
        assertThat(users.findAll()).hasSize(1)
        assertThat(socials.findAll().single().email).isEqualTo("user@example.com")
    }

    // ---- Apple 토큰 저장 요청(ACCOUNT 4-1-5, 5-5-7). 교환과 저장 동작은 AppleTokenRevokerTests가 본다. ----

    @Autowired private lateinit var storer: com.knk.manyak.auth.social.AppleRefreshTokenStorer

    @Autowired private lateinit var cipher: com.knk.manyak.auth.social.AppleTokenCipher
    @Autowired private lateinit var redis: org.springframework.data.redis.core.StringRedisTemplate

    private fun anyStore(target: com.knk.manyak.auth.social.AppleRefreshTokenStorer) = target.store(
        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
    )

    private fun complete(consentToken: String) = client.post().uri("/api/v1/auth/social/complete")
        .header("X-Manyak-Consent-Token", consentToken)
        .contentType(MediaType.APPLICATION_JSON).body(ALL_CONSENTS).exchange().expectStatus().isOk

    private fun pendingJson(): String = redis.keys("social_consent:*").single().let { redis.opsForValue().get(it)!! }

    @Test
    fun `동의 대기 전에 코드를 교환해 암호문만 보관하고 완료 뒤 교환 없이 저장한다`() {
        // 테스트 프로파일은 서명 키가 없어 실제 교환이 불가하다. 교환 결과(암호문)만 대체하고 저장 단계는 실제로 돈다.
        val ciphertext = cipher.encrypt("pending-refresh-token")
        org.mockito.Mockito.doReturn(ciphertext).`when`(storer).exchangeForPending(null, "apple-store", "code-at-start")

        val pending = json(social("apple", """{"idToken":"apple-store","nonce":"n1","authorizationCode":"code-at-start"}""").expectStatus().isOk)
        assertThat(pending["status"].asText()).isEqualTo("CONSENT_REQUIRED")
        // 인가 코드는 대기에 보관하지 않고 암호문만 둔다(ACCOUNT 5-1-4).
        assertThat(pendingJson()).doesNotContain("code-at-start").contains(ciphertext)

        complete(pending["consentToken"].asText())
        val publicId = users.findAll().single().publicId.toString()
        org.mockito.Mockito.verify(storer, org.mockito.Mockito.timeout(3000)).storeCiphertext(publicId, "apple-store", ciphertext)
        anyStore(org.mockito.Mockito.verify(storer, org.mockito.Mockito.never()))
        // 저장은 storeCiphertext 안에서 끝났다(위 verify가 호출 완료 뒤 통과). 로그 결과 대신 DB를 본다.
        val deadline = System.nanoTime() + 3_000_000_000
        while (socials.findAll().single().appleRefreshToken == null && System.nanoTime() < deadline) Thread.sleep(20)
        assertThat(cipher.decrypt(socials.findAll().single().appleRefreshToken!!)).isEqualTo("pending-refresh-token")

        // 이미 동의한 회원의 Apple 소셜 인증 완료는 요청의 코드로 커밋 뒤 저장을 요청한다.
        val again = json(social("apple", """{"idToken":"apple-store","nonce":"n2","authorizationCode":"code-at-login"}""").expectStatus().isOk)
        assertThat(again["status"].asText()).isEqualTo("COMPLETED")
        org.mockito.Mockito.verify(storer, org.mockito.Mockito.timeout(3000)).store(publicId, "apple-store", "code-at-login")
    }

    @Test
    fun `동의 대기 전 교환이 실패하면 암호문 없이 같은 대기 응답을 주고 완료 뒤 저장 요청도 없다`() {
        // 테스트 프로파일은 서명 키가 없어 실제 교환이 config_missing으로 실패한다(실패 종류별 로그는 단위 테스트가 본다).
        val pending = json(social("apple", """{"idToken":"apple-nocipher","nonce":"n","authorizationCode":"code"}""").expectStatus().isOk)
        val plain = json(social("apple", """{"idToken":"apple-nocode","nonce":"n"}""").expectStatus().isOk)

        assertThat(pending.propertyNames().asSequence().toSet()).isEqualTo(plain.propertyNames().asSequence().toSet())
        assertThat(pending["status"].asText()).isEqualTo("CONSENT_REQUIRED")
        org.mockito.Mockito.verify(storer).exchangeForPending(null, "apple-nocipher", "code")
        redis.keys("social_consent:*").forEach { assertThat(redis.opsForValue().get(it)).doesNotContain("\"code\"") }

        complete(pending["consentToken"].asText())
        org.mockito.Mockito.verify(storer, org.mockito.Mockito.after(300).never()).storeCiphertext(
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
        )
        anyStore(org.mockito.Mockito.verify(storer, org.mockito.Mockito.never()))
        assertThat(socials.findAll().single().appleRefreshToken).isNull()
    }

    @Test
    fun `저장이 실패해도 Apple 로그인은 성공하고 다른 제공자의 코드는 무시한다`() {
        val first = json(social("apple", """{"idToken":"apple-fail","nonce":"n"}""").expectStatus().isOk)
        complete(first["consentToken"].asText())
        anyStore(org.mockito.Mockito.doThrow(IllegalStateException("apple down")).`when`(storer))

        val again = json(social("apple", """{"idToken":"apple-fail","nonce":"n2","authorizationCode":"code"}""").expectStatus().isOk)
        assertThat(again["status"].asText()).isEqualTo("COMPLETED")
        assertThat(again["token"]["accessToken"].asText()).isNotBlank()
        org.mockito.Mockito.verify(storer, org.mockito.Mockito.timeout(3000))
            .store(users.findAll().single().publicId.toString(), "apple-fail", "code")

        org.mockito.Mockito.reset(storer)
        val google = json(social("google", """{"idToken":"google-code","authorizationCode":"ignored"}""").expectStatus().isOk)
        complete(google["consentToken"].asText())
        anyStore(org.mockito.Mockito.verify(storer, org.mockito.Mockito.after(300).never()))
        org.mockito.Mockito.verify(storer, org.mockito.Mockito.never()).exchangeForPending(
            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
        )
    }

    @Test
    fun `Apple 요청에 nonce가 없거나 비면 400이고 계정을 만들지 않는다`() {
        social("apple", """{"idToken":"apple-sub"}""").expectStatus().isBadRequest
            .expectBody().jsonPath("$.code").isEqualTo("BAD_REQUEST")
        social("apple", """{"idToken":"apple-sub","nonce":""}""").expectStatus().isBadRequest
        assertThat(users.findAll()).isEmpty()
    }

    @Test
    fun `Google 요청의 nonce는 무시한다`() {
        val pending = json(social("google", """{"idToken":"google-sub","nonce":"ignored"}""").expectStatus().isOk)
        assertThat(pending["status"].asText()).isEqualTo("CONSENT_REQUIRED")
    }

    @Test
    fun `호환 로그인의 apple은 인증 헤더와 무관하게 400이다`() {
        client.post().uri("/api/v1/auth/login/apple")
            .contentType(MediaType.APPLICATION_JSON).body("""{"idToken":"apple-sub","nonce":"raw"}""")
            .exchange().expectStatus().isBadRequest
        client.post().uri("/api/v1/auth/login/apple").header("Authorization", "Bearer stale")
            .contentType(MediaType.APPLICATION_JSON).body("""{"idToken":"apple-sub"}""")
            .exchange().expectStatus().isBadRequest
        assertThat(users.findAll()).isEmpty()
    }

    private companion object {
        const val ALL_CONSENTS = """{"terms":"v1.4","privacy":"v1.8","age14":"1"}"""
    }
}
