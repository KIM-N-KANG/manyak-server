package com.knk.manyak.story.block

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.RestSlackWebhookTransport
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.json.JsonMapper
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThatCode
import org.springframework.core.task.TaskRejectedException
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** MODERATION 5-5-13 차단 알림 형식과 실패 처리. 가짜 HTTP 서버로 본문을 받는다. */
class SlackAuthorBlockNotifierTests {
    private val block = UUID.randomUUID()
    private val story = UUID.randomUUID()
    private val appender = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(SlackAuthorBlockNotifier::class.java) as Logger

    @BeforeEach fun attach() { appender.start(); logger.addAppender(appender) }
    @AfterEach fun detach() { logger.detachAppender(appender) }

    private val meters = SimpleMeterRegistry()

    /** 실행기를 바로 돌리는 것으로 바꿔 전송 결과를 같은 스레드에서 본다. */
    private fun notifier(webhookUrl: String, executor: Executor = Executor { it.run() }) =
        SlackAuthorBlockNotifier(OpsSlack(RestSlackWebhookTransport(), "https://admin.test", "U000TEST1"), webhookUrl, executor, meters)

    private fun event(title: String = "스물한 글자가 넘는 아주 긴 <스토리> 제목입니다") = AuthorBlockedEvent(block, story, title)

    private fun warnings() = appender.list.filter { it.formattedMessage.startsWith("author_block_notification_failed") }

    @Test fun `차단 알림은 제목 앞 20자와 관리자 링크만 싣고 멘션하지 않는다`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok"))
            notifier(server.url("/hook").toString()).onAuthorBlocked(event())
            val text = JsonMapper().readTree(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())["text"].asString()

            assertThat(text).isEqualTo(
                "*작성자 차단 \"스물한 글자가 넘는 아주 긴 &lt;스토리…\"*\n<https://admin.test/stories/$story|관리자에서 보기>",
            )
            assertThat(text).doesNotContain("<@").doesNotContain(block.toString())
        }
        assertThat(warnings()).isEmpty()
    }

    @Test fun `웹훅이 500이면 예외 없이 차단 식별자와 예외 타입으로 경고만 남긴다`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500))
            notifier(server.url("/hook").toString()).onAuthorBlocked(event("짧은 제목"))
            assertThat(server.takeRequest(2, TimeUnit.SECONDS)).isNotNull()
        }
        val warning = warnings().single().formattedMessage
        assertThat(warning).contains("block=$block").contains("error=").doesNotContain("짧은 제목").doesNotContain("/hook")
    }

    @Test fun `웹훅이 비면 보내지 않고 경고를 남긴다`() {
        notifier("").onAuthorBlocked(event("짧은 제목"))
        assertThat(warnings().single().formattedMessage).isEqualTo("author_block_notification_failed block=$block error=${OpsSlack.WEBHOOK_UNSET}")
    }

    @Test fun `실행기가 알림 작업을 거부해도 예외를 넘기지 않고 차단 식별자로 경고와 지표를 남긴다`() {
        for (rejection in listOf(TaskRejectedException("포화"), RejectedExecutionException("종료"))) {
            val rejecting = notifier("https://hooks.slack.test/report", Executor { throw rejection })
            assertThatCode { rejecting.onAuthorBlocked(event("짧은 제목")) }.doesNotThrowAnyException()
        }
        assertThat(warnings().map { it.formattedMessage }).containsExactly(
            "author_block_notification_failed block=$block error=TaskRejectedException",
            "author_block_notification_failed block=$block error=RejectedExecutionException",
        )
        assertThat(meters.find(SlackAuthorBlockNotifier.METRIC_REJECTED).counter()?.count()).isEqualTo(2.0)
    }
}
