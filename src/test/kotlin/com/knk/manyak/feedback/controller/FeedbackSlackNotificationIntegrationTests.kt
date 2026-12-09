package com.knk.manyak.feedback.controller

import com.knk.manyak.feedback.repository.FeedbackRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import com.knk.manyak.support.loopbackUrl
import com.knk.manyak.support.startOnLoopback
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import java.util.concurrent.TimeUnit

/**
 * 피드백 등록이 커밋된 뒤 비동기로 Slack webhook 이 호출되는지,
 * 그리고 발송이 실패해도 등록 자체는 성공(201)하는지 검증한다.
 *
 * webhook URL 은 [MockWebServer] 주소를 @DynamicPropertySource 로 주입한다.
 */
class FeedbackSlackNotificationIntegrationTests : IntegrationTest() {

    companion object {
        private val slackServer = MockWebServer()

        @JvmStatic
        @BeforeAll
        fun startServer() {
            slackServer.startOnLoopback()
        }

        @JvmStatic
        @AfterAll
        fun stopServer() {
            slackServer.shutdown()
        }

        @JvmStatic
        @DynamicPropertySource
        fun registerWebhookUrl(registry: DynamicPropertyRegistry) {
            registry.add("manyak.slack.feedback-webhook-url") { slackServer.loopbackUrl("/hook") }
            // env(MANYAK_GOOGLE_FORM_FEEDBACK_ID) 오염까지 막아 실 구글 폼으로 발송하지 않도록 강제한다.
            registry.add("manyak.google-form.feedback.form-id") { "" }
        }
    }

    @Autowired
    private lateinit var restTestClient: RestTestClient

    @Autowired
    private lateinit var feedbackRepository: FeedbackRepository

    @Autowired
    private lateinit var databaseCleaner: DatabaseCleaner

    @BeforeEach
    fun setUp() {
        databaseCleaner.cleanAll()
    }

    @Test
    fun `피드백을 등록하면 커밋 후 Slack 알림이 발송된다`() {
        slackServer.enqueue(MockResponse().setResponseCode(200))

        restTestClient.post()
            .uri("/api/v1/feedbacks")
            .header("X-Manyak-Platform", "web").header("X-Manyak-App-Version", "2026.12.1")
            .header("x-vercel-ip-country", "KR").header("Accept-Language", "ko-KR")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"body":"알림 테스트 본문","platform":"IOS","appVersion":"1.0.0","email":"guest@example.com"}""")
            .exchange()
            .expectStatus().isCreated

        val recorded = requireNotNull(slackServer.takeRequest(3, TimeUnit.SECONDS)) {
            "커밋 후 비동기로 Slack webhook 이 호출되어야 한다"
        }
        assertThat(recorded.path).isEqualTo("/hook")
        // 게스트라 메타에 닉네임이 없고 링크와 멘션도 없다. 버전은 앱 버전 헤더, 이메일은 보내지 않는다(CHAT 5-4-9).
        val text = tools.jackson.databind.json.JsonMapper().readTree(recorded.body.readUtf8())["text"].asString()
        assertThat(text).isEqualTo("*💬 피드백*\nWeb, KR, ko, 2026.12.1\n> 알림 테스트 본문")
    }

    @Test
    fun `Slack 발송이 실패해도 피드백은 201로 저장된다`() {
        slackServer.enqueue(MockResponse().setResponseCode(500))

        restTestClient.post()
            .uri("/api/v1/feedbacks")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"body":"발송 실패해도 저장되어야 함"}""")
            .exchange()
            .expectStatus().isCreated

        assertThat(feedbackRepository.count()).isEqualTo(1)
        // 발송 시도 자체는 일어나야 한다.
        assertThat(slackServer.takeRequest(3, TimeUnit.SECONDS)).isNotNull()
    }
}
