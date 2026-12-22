package com.knk.manyak.chat.share

import com.knk.manyak.chat.dto.ChatShareReviewRule
import com.knk.manyak.chat.service.ChatQueryService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * 공유 검수 한 건(KNK-2500, CHAT BACKEND 4-1-9). AI 왕복은 트랜잭션 밖에서 하고, 반영은 [ChatShareReviewTransactions]가 회차를 확인한다.
 * 입력, 응답 본문, 예외 메시지는 로그에 남기지 않는다. DB 장애는 대기 행과 임대를 남겨 임대가 지난 뒤 다시 선점된다.
 */
@Component
class ChatShareReviewer(
    private val transactions: ChatShareReviewTransactions,
    private val reader: ChatQueryService,
    private val client: ChatShareModerationClient,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun run(row: ChatShareReviewRequested) {
        try {
            if (!transactions.isCurrent(row.id, row.attempt)) return
            val content = reader.readShareForReview(row.id)
            if (content == null) {
                // 원본 채팅이 삭제된 공유는 이미 열리지 않는다. AI를 부르지 않고 닫는다.
                transactions.fail(row.id, row.attempt, "CHAT_DELETED", transient = false)
                return
            }
            if (ChatShareReviewContent.exceedsLimit(content)) {
                transactions.fail(row.id, row.attempt, "INPUT_TOO_LARGE", transient = false)
                return
            }
            val request = ChatShareModerationRequest.of(UUID.fromString(content.id), content)
            val result = try {
                client.moderate(request).validated(request)
            } catch (ex: ChatShareModerationException) {
                log.warn("chat_share_review_failed share={} attempt={} code={} transient={}", row.id, row.attempt, ex.code, ex.transient)
                transactions.fail(row.id, row.attempt, ex.code, ex.transient)
                return
            } catch (ex: Exception) {
                log.warn("chat_share_review_failed share={} attempt={} error={}", row.id, row.attempt, ex.javaClass.simpleName)
                transactions.fail(row.id, row.attempt, "MODERATION_UNAVAILABLE", transient = true)
                return
            }
            when {
                result.errorCode != null ->
                    transactions.fail(row.id, row.attempt, result.errorCode, transient = result.errorCode == "MODEL_CALL_FAILED")
                result.decision == "APPROVED" -> transactions.approve(row.id, row.attempt, ChatShareReviewContent.hash(content.turns))
                else -> transactions.reject(row.id, row.attempt, result.issues.map { ChatShareReviewRule(it.path, it.rule) })
            }
        } catch (ex: Exception) {
            log.warn("chat_share_review_deferred share={} attempt={} error={}", row.id, row.attempt, ex.javaClass.simpleName)
        }
    }
}
