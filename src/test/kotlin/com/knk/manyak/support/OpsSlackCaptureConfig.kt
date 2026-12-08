package com.knk.manyak.support

import com.knk.manyak.global.observability.slack.IpCountryLookup
import com.knk.manyak.global.observability.slack.RestSlackWebhookTransport
import com.knk.manyak.global.observability.slack.SlackWebhookTransport
import org.awaitility.Awaitility.await
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import java.net.InetAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 운영 Slack 알림 캡처(platform 2-2). 공용 설정이 결제, 가입, 신고, 검수 보류 웹훅을 [SlackCapture.hook] 주소로 켜고
 * 이 가짜가 본문을 모은다. 그 주소가 아닌 웹훅(테스트가 띄운 가짜 HTTP 서버)은 실제로 보내 본문을 서버에서 확인하게 둔다.
 * 국가 DB는 [TEST_ADDRESS]만 [TEST_COUNTRY]로 답하는 조회기로 바꾼다. 둘 다 다른 테스트에 중립이다.
 */
@TestConfiguration
class OpsSlackCaptureConfig {
    @Bean @Primary fun slackCapture() = SlackCapture()

    @Bean @Primary
    fun testIpCountryLookup() = IpCountryLookup { if (it == InetAddress.ofLiteral(TEST_ADDRESS)) TEST_COUNTRY else null }

    companion object {
        /** 문서용 주소(RFC 5737). 국가 DB의 테스트 주소다. */
        const val TEST_ADDRESS = "203.0.113.7"
        const val TEST_COUNTRY = "NZ"
    }
}

class SlackCapture : SlackWebhookTransport {
    data class Message(val webhookUrl: String, val text: String)

    val messages = CopyOnWriteArrayList<Message>()
    /** 설정하면 받은 뒤 이 예외를 던진다(Slack 5xx, 연결 실패 흉내). 테스트가 끝나면 [reset]한다. */
    @Volatile var failure: RuntimeException? = null
    private val real = RestSlackWebhookTransport()

    override fun post(webhookUrl: String, text: String) {
        messages += Message(webhookUrl, text)
        failure?.let { throw it }
        if (!webhookUrl.startsWith(HOOK_BASE)) real.post(webhookUrl, text)
    }

    fun reset() { messages.clear(); failure = null }

    /** [channel] 웹훅으로 받은 본문. */
    fun texts(channel: String): List<String> = messages.filter { it.webhookUrl == hook(channel) }.map { it.text }

    /** 커밋 뒤 비동기로 오는 알림을 [count]건 받을 때까지 기다린다. */
    fun await(channel: String, count: Int = 1): List<String> {
        await().atMost(Duration.ofSeconds(5)).until { texts(channel).size >= count }
        return texts(channel)
    }

    /** 보내지 않았음을 확인하려고 비동기 리스너가 돌 시간을 잠깐 준다. */
    fun quietly(channel: String): List<String> {
        Thread.sleep(300)
        return texts(channel)
    }

    companion object {
        const val HOOK_BASE = "https://hooks.slack.test/"
        fun hook(channel: String) = HOOK_BASE + channel
    }
}
