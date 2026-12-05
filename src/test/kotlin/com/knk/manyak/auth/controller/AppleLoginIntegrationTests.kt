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

    @BeforeEach fun clean() = cleaner.cleanAll()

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

    @Test
    fun `동의 완료는 대기에 보관한 코드로, 소셜 인증 완료는 요청의 코드로 커밋 뒤 저장을 요청한다`() {
        val pending = json(social("apple", """{"idToken":"apple-store","nonce":"n1","authorizationCode":"code-at-start"}""").expectStatus().isOk)
        assertThat(pending["status"].asText()).isEqualTo("CONSENT_REQUIRED")
        org.mockito.Mockito.verify(storer, org.mockito.Mockito.after(200).never())
            .store(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any())

        client.post().uri("/api/v1/auth/social/complete")
            .header("X-Manyak-Consent-Token", pending["consentToken"].asText())
            .contentType(MediaType.APPLICATION_JSON).body(ALL_CONSENTS).exchange().expectStatus().isOk
        val publicId = users.findAll().single().publicId.toString()
        org.mockito.Mockito.verify(storer, org.mockito.Mockito.timeout(3000)).store(publicId, "apple-store", "code-at-start")

        val again = json(social("apple", """{"idToken":"apple-store","nonce":"n2","authorizationCode":"code-at-login"}""").expectStatus().isOk)
        assertThat(again["status"].asText()).isEqualTo("COMPLETED")
        org.mockito.Mockito.verify(storer, org.mockito.Mockito.timeout(3000)).store(publicId, "apple-store", "code-at-login")
    }

    @Test
    fun `저장이 실패해도 Apple 로그인은 성공하고 다른 제공자의 코드는 무시한다`() {
        org.mockito.Mockito.doThrow(IllegalStateException("apple down")).`when`(storer)
            .store(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any())
        val pending = json(social("apple", """{"idToken":"apple-fail","nonce":"n","authorizationCode":"code"}""").expectStatus().isOk)
        client.post().uri("/api/v1/auth/social/complete")
            .header("X-Manyak-Consent-Token", pending["consentToken"].asText())
            .contentType(MediaType.APPLICATION_JSON).body(ALL_CONSENTS).exchange().expectStatus().isOk
            .expectBody().jsonPath("$.accessToken").isNotEmpty
        org.mockito.Mockito.verify(storer, org.mockito.Mockito.timeout(3000))
            .store(users.findAll().single().publicId.toString(), "apple-fail", "code")

        org.mockito.Mockito.reset(storer)
        val google = json(social("google", """{"idToken":"google-code","authorizationCode":"ignored"}""").expectStatus().isOk)
        client.post().uri("/api/v1/auth/social/complete")
            .header("X-Manyak-Consent-Token", google["consentToken"].asText())
            .contentType(MediaType.APPLICATION_JSON).body(ALL_CONSENTS).exchange().expectStatus().isOk
        org.mockito.Mockito.verify(storer, org.mockito.Mockito.after(300).never())
            .store(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any())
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
