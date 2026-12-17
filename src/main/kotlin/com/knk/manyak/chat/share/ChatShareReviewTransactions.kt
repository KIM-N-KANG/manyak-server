package com.knk.manyak.chat.share

import com.knk.manyak.chat.dto.ChatShareReviewRule
import com.knk.manyak.chat.dto.ChatShareReviewStatus
import com.knk.manyak.chat.entity.StoryChatShare
import com.knk.manyak.chat.repository.StoryChatShareRepository
import com.knk.manyak.story.submission.SubmissionRetryPolicy
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/** 보류 전환 커밋 뒤 운영 Slack에 한 번 알린다. 공유 토큰과 원인 코드만 담는다(CHAT BACKEND 4-1-9). */
/** 보류 알림 이벤트. 공유 토큰(public_id)은 승인되면 열람 권한이라 싣지 않고 공유 행 내부 ID만 싣는다. */
data class ChatShareReviewHeld(val shareRowId: Long, val reason: String, val attempts: Int)

/**
 * 공유 검수 결과 반영(KNK-2500, CHAT BACKEND 4-1-9). 모든 반영은 공유 행을 잠그고 회차와 대기 상태를 확인한 뒤에만 한다.
 * 재생성과 입력 수정의 되돌림은 채팅 잠금 안에서 회차를 올리므로, 그 뒤 도착한 앞 회차 결과는 여기서 버려진다.
 * 이 클래스는 채팅 행을 잠그지 않아 잠금 순서(채팅 다음 공유)가 뒤집히지 않는다.
 */
@Service
class ChatShareReviewTransactions(
    private val shares: StoryChatShareRepository,
    private val retries: SubmissionRetryPolicy,
    private val events: ApplicationEventPublisher,
) {
    /** 승인. [hash]는 검수 요청에 쓴 턴의 해시다. */
    @Transactional
    fun approve(id: Long, attempt: Int, hash: String) {
        val row = pending(id, attempt) ?: return
        decide(row, ChatShareReviewStatus.APPROVED, null)
        row.reviewedHash = hash
        row.reviewRules = emptyList()
    }

    /** 내용 반려. 규칙 코드와 경로만 남긴다. */
    @Transactional
    fun reject(id: Long, attempt: Int, rules: List<ChatShareReviewRule>) {
        val row = pending(id, attempt) ?: return
        decide(row, ChatShareReviewStatus.REJECTED, null)
        row.reviewRules = rules
    }

    /** 실패. [transient]면 1분, 5분 뒤 재시도하고 그 뒤 보류한다. 아니면 `FAILED`로 닫는다. */
    @Transactional
    fun fail(id: Long, attempt: Int, code: String, transient: Boolean) {
        val row = pending(id, attempt) ?: return
        if (!transient) {
            decide(row, ChatShareReviewStatus.FAILED, code)
            return
        }
        val now = Instant.now()
        row.reviewDispatchedAt = null
        row.reviewErrorCode = code
        val delay = retries.delays.getOrNull(row.reviewRetryCount)
        if (delay != null) {
            row.reviewNextAttemptAt = now.plus(delay)
            row.reviewRetryCount++
        } else {
            row.reviewNextAttemptAt = null
            row.reviewHeldAt = now
            events.publishEvent(ChatShareReviewHeld(row.id, code, row.reviewRetryCount + 1))
        }
    }

    /** 선점한 그 회차의 대기 행인지. 되돌림이나 재선점으로 회차가 바뀌었으면 거짓이라 AI를 부르지 않는다. */
    @Transactional
    fun isCurrent(id: Long, attempt: Int): Boolean = pending(id, attempt) != null

    private fun pending(id: Long, attempt: Int): StoryChatShare? = shares.lockById(id)?.takeIf {
        it.reviewStatus == ChatShareReviewStatus.PENDING && it.reviewAttempt == attempt &&
            it.reviewNextAttemptAt == null && it.reviewHeldAt == null
    }

    private fun decide(row: StoryChatShare, status: ChatShareReviewStatus, code: String?) {
        row.reviewStatus = status
        row.reviewErrorCode = code
        row.reviewDispatchedAt = null
        row.reviewedAt = Instant.now()
    }
}
