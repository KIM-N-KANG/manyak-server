package com.knk.manyak.story.block

import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.SlackText
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionalEventListener

/**
 * 새 차단을 커밋 뒤 비동기로 신고 웹훅에 한 번 알린다(MODERATION 4-1-16, 5-4-7). 제목에 기준 스토리 제목 앞 20자, 메타 줄에 관리자 링크만 싣고
 * 차단한 회원의 닉네임, 요청 메타, 작성자 정보는 싣지 않는다. 멘션하지 않는다.
 * 웹훅 미설정과 전송 실패는 `author_block_notification_failed` 경고만 남기고 재전송하지 않는다. 차단 응답은 이미 나갔다.
 */
@Component
class SlackAuthorBlockNotifier(
    private val slack: OpsSlack,
    @Value("\${manyak.slack.report-webhook-url:}") private val webhookUrl: String,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Async
    @TransactionalEventListener
    fun onAuthorBlocked(event: AuthorBlockedEvent) {
        val failure = slack.deliver(webhookUrl, "작성자 차단", text(event)) ?: return
        log.warn("author_block_notification_failed block={} error={}", event.blockId, failure)
    }

    internal fun text(event: AuthorBlockedEvent): String = SlackText.message(
        SlackText.title("작성자 차단 \"${SlackText.excerpt(event.storyTitle, 20)}\""),
        slack.adminLink("/stories/${event.storyPublicId}"),
    )
}
