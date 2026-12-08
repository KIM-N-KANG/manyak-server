package com.knk.manyak.feedback.notification

import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.feedback.event.FeedbackCreatedEvent
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.SlackText
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/**
 * Slack Incoming Webhook으로 신규 피드백을 알린다(CHAT 5-4-9, platform 2-2 형식).
 * 닉네임 줄과 공통 칸 사이에 본문 전체를 인용 블록으로 넣고 이메일은 보내지 않는다. 웹훅이 비면 건너뛰고 실패는 [OpsSlack]이 흡수한다.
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
        // 버전은 앱 버전 헤더. 헤더가 없으면 피드백 본문의 앱 버전을 쓴다. 게스트는 연결할 화면이 없어 링크가 `-`이고 닉네임 줄도 없다.
        // 다른 알림의 3줄 형식에 인용 블록이 끼므로 SlackText.alert 대신 줄을 직접 잇는다.
        return listOfNotNull(
            "💬 피드백",
            SlackText.nickname(member?.nickname),
            SlackText.quote(event.body),
            SlackText.requestLine(
                SlackText.platform(request.platform), request.country, request.language, request.appVersion ?: event.appVersion,
                member?.let { slack.adminLink("/members/${it.publicId}") },
            ),
        ).filter(String::isNotEmpty).joinToString("\n")
    }
}
