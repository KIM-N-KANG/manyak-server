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

/** ACCOUNT 5-4-7 탈퇴 Slack 알림 형식. 가짜 HTTP 서버로 본문을 받는다. */
class WithdrawalSlackNotifierTests {
    private val slack = OpsSlack(RestSlackWebhookTransport(), "https://admin.test", "U000TEST")

    @Test fun `탈퇴는 굵은 제목에 가입 경로, 메타에 요청 값만 싣고 닉네임과 링크와 멘션은 없다`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok"))
            WithdrawalSlackNotifier(slack, server.url("/hook").toString())
                .onAccountWithdrawn(AccountWithdrawn(SocialProvider.KAKAO, OpsRequestContext("android", "NZ", "en", "1.9.2")))
            val text = JsonMapper().readTree(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())["text"].asString()

            assertThat(text).isEqualTo("*👋 탈퇴 Kakao*\nAndroid, NZ, en, 1.9.2")
            assertThat(text).doesNotContain("탈퇴한 사용자").doesNotContain("<@").doesNotContain("admin.test")
        }
    }

    @Test fun `요청 값이 없는 칸은 빼고 하나도 없으면 메타 줄을 빼며 가입 경로가 없으면 제목만 쓴다`() {
        val notifier = WithdrawalSlackNotifier(slack, "unused")
        assertThat(notifier.text(AccountWithdrawn(SocialProvider.GOOGLE, OpsRequestContext("ios", null, "ko", null))))
            .isEqualTo("*👋 탈퇴 Google*\niOS, ko")
        assertThat(notifier.text(AccountWithdrawn(SocialProvider.APPLE, OpsRequestContext.NONE))).isEqualTo("*👋 탈퇴 Apple*")
        assertThat(notifier.text(AccountWithdrawn(null, OpsRequestContext("web", "KR", null, "<1>")))).isEqualTo("*👋 탈퇴*\nWeb, KR, &lt;1&gt;")
    }
}
