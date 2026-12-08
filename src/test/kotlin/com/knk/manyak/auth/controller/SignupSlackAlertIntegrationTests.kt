package com.knk.manyak.auth.controller

import com.knk.manyak.auth.dto.SocialProvider
import com.knk.manyak.auth.repository.SocialAccountRepository
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import com.knk.manyak.support.OpsSlackCaptureConfig
import com.knk.manyak.support.SlackCapture
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.json.JsonMapper

/** ACCOUNT 5-5-2 가입 Slack 알림과 알림의 요청 값. 본문은 공용 설정의 가짜 전송기가 모은다. */
@ExtendWith(OutputCaptureExtension::class)
class SignupSlackAlertIntegrationTests : IntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var socials: SocialAccountRepository
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var slack: SlackCapture

    @BeforeEach fun clean() { cleaner.cleanAll(); slack.reset() }

    private fun login(provider: String, sub: String, headers: Map<String, String> = emptyMap()): String {
        val body = client.post().uri("/api/v1/auth/login/$provider").headers { h -> headers.forEach(h::add) }
            .contentType(MediaType.APPLICATION_JSON).body("""{"idToken":"$sub"}""")
            .exchange().expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody!!
        return JsonMapper().readTree(body)["accessToken"].asString()
    }

    private fun memberLink(provider: SocialProvider, sub: String): String {
        val user = users.findById(socials.findByProviderAndProviderUserId(provider, sub)!!.userId).orElseThrow()
        return "<https://admin.test/members/${user.publicId}|관리자에서 보기>"
    }

    private fun nicknameOf(provider: SocialProvider, sub: String) =
        users.findById(socials.findByProviderAndProviderUserId(provider, sub)!!.userId).orElseThrow().nickname.take(12)

    @Test fun `새 계정 생성은 커밋 뒤 한 번 알리고 기존 계정 로그인은 알리지 않는다`() {
        login("kakao", "signup-sub", mapOf(
            "X-Manyak-Platform" to "web", "X-Manyak-App-Version" to "2026.12.1", "x-vercel-ip-country" to "JP",
            "Accept-Language" to "ko-KR,en;q=0.8",
        ))
        login("kakao", "signup-sub")

        assertThat(slack.await("signup").single()).isEqualTo(
            "🎉 가입 | Kakao\n${nicknameOf(SocialProvider.KAKAO, "signup-sub")}\n" +
                "Web | JP | ko | 2026.12.1 | ${memberLink(SocialProvider.KAKAO, "signup-sub")}",
        )
        assertThat(slack.quietly("signup")).hasSize(1)
    }

    @Test fun `앱은 국가 DB로 국가를 정하고 찾지 못하거나 형식 아닌 값은 -이며 IP와 공개 식별자는 본문에 없다`() {
        login("google", "ios-sub", mapOf(
            "X-Manyak-Platform" to "ios", "X-Manyak-App-Version" to "1.2.0", "X-Forwarded-For" to OpsSlackCaptureConfig.TEST_ADDRESS,
            "Accept-Language" to "*",
        ))
        login("kakao", "unknown-sub", mapOf("X-Manyak-Platform" to "android", "X-Forwarded-For" to "198.51.100.9"))

        val texts = slack.await("signup", 2)
        val ios = texts.single { it.startsWith("🎉 가입 | Google") }
        assertThat(ios.lines().last()).startsWith("iOS | ${OpsSlackCaptureConfig.TEST_COUNTRY} | - | 1.2.0 | <")
        assertThat(texts.single { it.startsWith("🎉 가입 | Kakao") }.lines().last()).startsWith("Android | - | - | - | <")
        val google = users.findById(socials.findByProviderAndProviderUserId(SocialProvider.GOOGLE, "ios-sub")!!.userId).orElseThrow()
        assertThat(ios).doesNotContain(OpsSlackCaptureConfig.TEST_ADDRESS).doesNotContain("user@example.com")
        assertThat(ios.split(google.publicId.toString())).describedAs("공개 식별자는 링크 경로에만").hasSize(2)
    }

    @Test fun `탈퇴 뒤 같은 소셜 신원으로 재가입하면 재가입으로 알린다`() {
        val token = login("google", "rejoin-sub")
        client.delete().uri("/api/v1/users/me").header("Authorization", "Bearer $token").exchange().expectStatus().isNoContent
        slack.await("signup")

        login("google", "rejoin-sub")

        val rejoined = slack.await("signup", 2).last()
        assertThat(rejoined.lines()[1]).isEqualTo("${nicknameOf(SocialProvider.GOOGLE, "rejoin-sub")} | 재가입")
    }

    @Test fun `Slack 전송이 실패해도 가입은 성공하고 WARN을 남긴다`(output: CapturedOutput) {
        slack.failure = IllegalStateException("Slack 연결 실패")

        login("google", "fail-sub")

        assertThat(socials.findByProviderAndProviderUserId(SocialProvider.GOOGLE, "fail-sub")).isNotNull
        slack.await("signup")
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
            .until { output.out.contains("가입 Slack 알림 발송에 실패했습니다.") }
    }
}
