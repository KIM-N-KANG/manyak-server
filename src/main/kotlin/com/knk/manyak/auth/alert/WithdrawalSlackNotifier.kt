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

/**
 * 회원 탈퇴의 운영 알림 신호(ACCOUNT 5-4-7). 같은 트랜잭션 안의 정리 신호 [com.knk.manyak.auth.event.UserWithdrawnEvent]와 따로 둔다.
 * [provider]는 탈퇴 직전 활성 연동 중 가장 먼저 연결된 제공자이고 연동이 없으면 null이다. 닉네임은 담지 않는다.
 * 두 값 모두 익명화와 연동 해제 전에, 요청 스레드에서 잡는다.
 */
data class AccountWithdrawn(
    val provider: SocialProvider?,
    val request: OpsRequestContext,
)

/** 탈퇴 Slack 알림. 탈퇴가 커밋된 뒤 비동기로 한 번 보내고 실패는 탈퇴에 영향을 주지 않는다. 채널은 가입 알림과 같고 링크와 멘션은 없다. */
@Component
class WithdrawalSlackNotifier(
    private val slack: OpsSlack,
    @Value("\${manyak.slack.signup-webhook-url:}") private val webhookUrl: String,
) {
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onAccountWithdrawn(event: AccountWithdrawn) = slack.send(webhookUrl, "탈퇴", text(event))

    internal fun text(event: AccountWithdrawn): String = SlackText.message(
        SlackText.title(listOfNotNull("👋 탈퇴", event.provider?.name?.lowercase()?.replaceFirstChar(Char::uppercase)).joinToString(" ")),
        SlackText.meta(null, event.request),
    )
}
