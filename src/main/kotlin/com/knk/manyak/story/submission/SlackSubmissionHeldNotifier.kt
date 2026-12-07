package com.knk.manyak.story.submission

import com.knk.manyak.global.observability.slack.OpsRequestContext
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.SlackText
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionalEventListener
import java.util.UUID

/** [request]는 제출본에 저장한 접수 요청의 값이다. 보류는 요청 밖(검수 실행기)에서 일어나 저장 값을 쓴다. */
data class SubmissionHeld(
    val submissionId: UUID, val kind: SubmissionKind, val reason: String, val attempts: Int,
    val request: OpsRequestContext = OpsRequestContext.NONE,
)

/**
 * 보류 전환 커밋 뒤 한 번 발송한다(MODERATION 5-4-7, platform 2-2 형식). 호출자는 이미 전용 검수 실행기이며 기본 @Async를 쓰지 않는다.
 * 전용 웹훅이 비면 신고 웹훅을 쓰고(설정), 둘 다 없으면 경고 로그만 남긴다. 3줄은 제출본에 저장한 접수 요청의 값이다.
 */
@Component
class SlackSubmissionHeldNotifier(
    private val slack: OpsSlack,
    @Value("\${manyak.slack.moderation-webhook-url:}") private val webhookUrl: String,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @TransactionalEventListener
    fun onHeld(event: SubmissionHeld) {
        if (webhookUrl.isBlank()) {
            log.warn("moderation_held submission={} kind={} reason={} attempts={}", event.submissionId, event.kind, event.reason, event.attempts)
            return
        }
        slack.send(webhookUrl, "검수 보류", text(event))
    }

    internal fun text(event: SubmissionHeld): String = SlackText.alert(
        listOf("⏸️ 검수 보류", if (event.kind == SubmissionKind.CREATE) "생성" else "수정"),
        listOf("사유 ${SlackText.escape(event.reason)}", "시도 ${event.attempts}회"),
        SlackText.requestLine(event.request, slack.adminLink("/moderation/submissions/${event.submissionId}")),
    )
}
