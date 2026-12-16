package com.knk.manyak.story.block

import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.SlackText
import org.slf4j.LoggerFactory
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionalEventListener
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * 새 차단을 커밋 뒤 비동기로 신고 웹훅에 한 번 알린다(MODERATION 4-1-16, 5-4-7). 제목에 기준 스토리 제목 앞 20자, 메타 줄에 관리자 링크만 싣고
 * 차단한 회원의 닉네임, 요청 메타, 작성자 정보는 싣지 않는다. 멘션하지 않는다.
 * 웹훅 미설정과 전송 실패는 `author_block_notification_failed` 경고만 남기고 재전송하지 않는다. 차단 응답은 이미 나갔다.
 *
 * `@Async`를 쓰지 않고 커밋 뒤 리스너가 직접 실행기에 넘긴다. `@Async`는 실행기가 포화나 종료로 거부하면 그 예외가 커밋 뒤 콜백에서
 * 요청 스레드로 올라가 이미 커밋된 차단이 오류 응답이 된다. 여기서는 거부를 잡아 같은 경고(예외 타입만)와 [METRIC_REJECTED]로 남긴다.
 */
@Component
class SlackAuthorBlockNotifier(
    private val slack: OpsSlack,
    @Value("\${manyak.slack.report-webhook-url:}") private val webhookUrl: String,
    @Qualifier("taskExecutor") private val executor: Executor,
    meters: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val rejected = Counter.builder(METRIC_REJECTED).register(meters)

    @TransactionalEventListener
    fun onAuthorBlocked(event: AuthorBlockedEvent) {
        try {
            executor.execute { send(event) }
        } catch (ex: RejectedExecutionException) {
            rejected.increment()
            warn(event, ex.javaClass.simpleName)
        }
    }

    private fun send(event: AuthorBlockedEvent) {
        val failure = slack.deliver(webhookUrl, "작성자 차단", text(event)) ?: return
        warn(event, failure)
    }

    private fun warn(event: AuthorBlockedEvent, error: String) =
        log.warn("author_block_notification_failed block={} error={}", event.blockId, error)

    internal fun text(event: AuthorBlockedEvent): String = SlackText.message(
        SlackText.title("작성자 차단 \"${SlackText.excerpt(event.storyTitle, 20)}\""),
        slack.adminLink("/stories/${event.storyPublicId}"),
    )

    companion object {
        /** 커밋 뒤 알림 작업을 실행기가 거부한 횟수. */
        const val METRIC_REJECTED = "story.author_block.notification.rejected"
    }
}
