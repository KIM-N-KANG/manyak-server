package com.knk.manyak.story.report

import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.SlackText
import com.knk.manyak.story.dto.StoryReportReason
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Component

/**
 * Slack Incoming Webhook으로 신고 접수를 알린다(KNK-1020, STORY 5-4-9, platform 2-2 형식). 신고 상세는 보내지 않는다.
 * 신고 저장은 트랜잭션 없이 이뤄지므로(멱등 유니크 흡수, 좋아요 선례) @TransactionalEventListener가 아니라
 * 평문 @EventListener와 @Async로 요청 스레드와 분리한다. 웹훅이 비면 건너뛰고 실패는 [OpsSlack]이 흡수한다.
 */
@Component
class SlackStoryReportNotifier(
    private val slack: OpsSlack,
    private val accounts: AccountQueryService,
    @Value("\${manyak.slack.report-webhook-url:}") private val webhookUrl: String,
) {
    @Async
    @EventListener
    fun onStoryReported(event: StoryReportedEvent) = slack.send(webhookUrl, "신고", text(event))

    internal fun text(event: StoryReportedEvent): String = SlackText.message(
        SlackText.title("🚨 신고 ${reasonLabel(event.reason)} \"${SlackText.excerpt(event.storyTitle, 20)}\"", slack.mention),
        SlackText.meta(
            SlackText.nickname(accounts.profileOf(event.reporterUserId)?.nickname), event.request,
            link = slack.adminLink("/stories/${event.storyPublicId}"),
        ),
    )

    private fun reasonLabel(reason: StoryReportReason) = when (reason) {
        StoryReportReason.SPAM -> "스팸"
        StoryReportReason.INAPPROPRIATE -> "부적절"
        StoryReportReason.ETC -> "기타"
    }
}
