package com.knk.manyak.feedback.notification

import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.feedback.event.FeedbackCreatedEvent
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.SlackText
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/**
 * Slack Incoming Webhook으로 신규 피드백을 알린다(CHAT 5-4-9, platform 2-2 형식).
 * 본문은 앞 30자만 보내고 이메일은 보내지 않는다. 웹훅이 비면 건너뛰고 실패는 [OpsSlack]이 흡수한다.
 */
@Component
class SlackFeedbackNotifier(
    private val slack: OpsSlack,
    private val accounts: AccountQueryService,
    @Value("\${manyak.slack.feedback-webhook-url:}") private val webhookUrl: String,
) : FeedbackNotifier {

    override fun notifyCreated(event: FeedbackCreatedEvent) = slack.send(webhookUrl, "피드백", text(event))

    internal fun text(event: FeedbackCreatedEvent): String {
        val member = event.userId?.let(accounts::profileOf)
        val request = event.request
        // 버전은 앱 버전 헤더. 헤더가 없으면 피드백 본문의 앱 버전을 쓴다. 게스트는 연결할 화면이 없어 링크가 `-`다.
        return SlackText.alert(
            listOf("💬 피드백"),
            listOf(SlackText.nickname(member?.nickname), SlackText.excerpt(event.body, 30)),
            SlackText.requestLine(
                SlackText.platform(request.platform), request.country, request.language, request.appVersion ?: event.appVersion,
                member?.let { slack.adminLink("/members/${it.publicId}") },
            ),
        )
    }
}
