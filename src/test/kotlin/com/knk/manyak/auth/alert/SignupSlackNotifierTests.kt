package com.knk.manyak.auth.alert

import com.knk.manyak.auth.dto.SocialProvider
import com.knk.manyak.global.observability.slack.OpsRequestContext
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.RestSlackWebhookTransport
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.TimeUnit

/** ACCOUNT 5-4-7 가입 Slack 알림 형식. 가짜 HTTP 서버로 본문을 받는다. */
class SignupSlackNotifierTests {
    private val slack = OpsSlack(RestSlackWebhookTransport(), "https://admin.test")
    private val member = UUID.randomUUID()

    @Test fun `가입은 제공자, 닉네임, 재가입 표시, 요청 값과 회원 상세 링크를 3줄로 보낸다`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok"))
            SignupSlackNotifier(slack, server.url("/hook").toString())
                .onAccountCreated(AccountCreated(member, "느긋한 고양이", SocialProvider.KAKAO, rejoined = true, OpsRequestContext("android", "NZ", "en", "1.9.2")))
            val text = JsonMapper().readTree(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())["text"].asString()

            assertThat(text).isEqualTo("🎉 가입 | Kakao\n느긋한 고양이 | 재가입\nAndroid | NZ | en | 1.9.2 | <https://admin.test/members/$member|관리자에서 보기>")
        }
        val notifier = SignupSlackNotifier(slack, "unused")
        assertThat(notifier.text(AccountCreated(member, "<b>", SocialProvider.APPLE, false, OpsRequestContext.NONE)))
            .isEqualTo("🎉 가입 | Apple\n&lt;b&gt;\n- | - | - | - | <https://admin.test/members/$member|관리자에서 보기>")
        assertThat(notifier.text(AccountCreated(member, "닉", SocialProvider.GOOGLE, false, OpsRequestContext.NONE))).startsWith("🎉 가입 | Google\n")
    }
}
