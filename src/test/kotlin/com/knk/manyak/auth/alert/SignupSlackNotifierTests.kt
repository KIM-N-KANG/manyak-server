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
import java.util.concurrent.TimeUnit

/** ACCOUNT 5-4-7 가입 Slack 알림 형식. 가짜 HTTP 서버로 본문을 받는다. */
class SignupSlackNotifierTests {
    private val slack = OpsSlack(RestSlackWebhookTransport(), "https://admin.test", "U000TEST")

    @Test fun `가입은 굵은 제목에 제공자, 재가입이면 재가입 제목, 메타에 닉네임과 요청 값을 싣고 링크와 멘션은 없다`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok"))
            SignupSlackNotifier(slack, server.url("/hook").toString())
                .onAccountCreated(AccountCreated("느긋한 고양이", SocialProvider.KAKAO, rejoined = true, OpsRequestContext("android", "NZ", "en", "1.9.2")))
            val text = JsonMapper().readTree(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())["text"].asString()

            assertThat(text).isEqualTo("*🎉 재가입 Kakao*\n느긋한 고양이, Android, NZ, en, 1.9.2")
        }
        val notifier = SignupSlackNotifier(slack, "unused")
        // 요청 값이 없으면 메타에서 빠진다(`-` 없음).
        assertThat(notifier.text(AccountCreated("<b>", SocialProvider.APPLE, false, OpsRequestContext.NONE))).isEqualTo("*🎉 가입 Apple*\n&lt;b&gt;")
        assertThat(notifier.text(AccountCreated("닉", SocialProvider.GOOGLE, false, OpsRequestContext("ios", null, "ko", null))))
            .isEqualTo("*🎉 가입 Google*\n닉, iOS, ko")
    }
}
