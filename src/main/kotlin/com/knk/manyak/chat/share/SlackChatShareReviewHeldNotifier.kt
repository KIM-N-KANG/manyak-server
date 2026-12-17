package com.knk.manyak.chat.share

import com.knk.manyak.global.observability.slack.OpsRequestContext
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.SlackText
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionalEventListener

/**
 * 공유 검수 보류 알림(KNK-2500, CHAT BACKEND 4-1-9). 보류 커밋 뒤 한 번, 스토리 검수 보류와 같은 웹훅으로 보낸다.
 * 공유 행 내부 ID와 원인 코드만 싣는다. 공유 토큰(public_id)은 승인되면 열람 권한이라 싣지 않는다. 웹훅이 비면 경고 로그만 남기고, 발송 실패는 [OpsSlack]이 삼킨다.
 */
@Component
class SlackChatShareReviewHeldNotifier(
    private val slack: OpsSlack,
    @Value("\${manyak.slack.moderation-webhook-url:}") private val webhookUrl: String,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @TransactionalEventListener
    fun onHeld(event: ChatShareReviewHeld) {
        if (webhookUrl.isBlank()) {
            log.warn("chat_share_review_held share={} reason={} attempts={}", event.shareRowId, event.reason, event.attempts)
            return
        }
        slack.send(webhookUrl, "공유 검수 보류", text(event))
    }

    internal fun text(event: ChatShareReviewHeld): String = SlackText.message(
        SlackText.title("⏸️ 공유 검수 보류 ${SlackText.escape(event.reason)}", slack.mention),
        SlackText.meta(null, OpsRequestContext.NONE, first = "시도 ${event.attempts}회, 공유 행 ${event.shareRowId}"),
    )
}
