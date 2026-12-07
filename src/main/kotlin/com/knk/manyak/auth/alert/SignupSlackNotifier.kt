package com.knk.manyak.auth.alert

import com.knk.manyak.auth.dto.SocialProvider
import com.knk.manyak.global.observability.slack.OpsRequestContext
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.SlackText
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import java.util.UUID

/** 새 계정 생성(재가입 포함). 기존 계정 로그인과 동의 재제출은 계정을 만들지 않아 발행하지 않는다(ACCOUNT 5-4-7). */
data class AccountCreated(
    val publicId: UUID,
    val nickname: String,
    val provider: SocialProvider,
    val rejoined: Boolean,
    val request: OpsRequestContext,
)

/** 가입 Slack 알림. 계정 생성이 커밋된 뒤 비동기로 한 번 보내고 실패는 가입에 영향을 주지 않는다. */
@Component
class SignupSlackNotifier(
    private val slack: OpsSlack,
    @Value("\${manyak.slack.signup-webhook-url:}") private val webhookUrl: String,
) {
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onAccountCreated(event: AccountCreated) = slack.send(webhookUrl, "가입", text(event))

    internal fun text(event: AccountCreated): String = SlackText.alert(
        listOf("🎉 가입", event.provider.name.lowercase().replaceFirstChar(Char::uppercase)),
        listOf(SlackText.nickname(event.nickname), "재가입".takeIf { event.rejoined }),
        SlackText.requestLine(event.request, slack.adminLink("/members/${event.publicId}")),
    )
}
