package com.knk.manyak.chat.share

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant

/** 선점 1회. [attempt]는 선점이 올린 회차이고 결과 반영 때 같아야 한다. */
data class ChatShareReviewRequested(val id: Long, val attempt: Int)

/**
 * 빈 실행 슬롯에 들어갈 공유만 짧은 독립 트랜잭션으로 선점한다(KNK-2500, CHAT BACKEND 4-1-9). 스토리 검수 선점과 같은 방식이다.
 * 임대가 지난 선점은 다시 선점하고, 그때 회차가 올라 앞 실행의 늦은 결과를 버린다.
 */
@Repository
class ChatShareReviewStore(private val jdbc: JdbcTemplate) {
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun claim(now: Instant, lease: Duration, limit: Int): List<ChatShareReviewRequested> {
        if (limit <= 0) return emptyList()
        val rows = jdbc.query(
            """
            SELECT id, review_attempt FROM story_chat_shares
            WHERE review_status = 'PENDING' AND review_held_at IS NULL
              AND (review_next_attempt_at IS NULL OR review_next_attempt_at <= ?)
              AND (review_dispatched_at IS NULL OR review_dispatched_at <= ?)
            ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED
            """.trimIndent(),
            { rs, _ -> ChatShareReviewRequested(rs.getLong("id"), rs.getInt("review_attempt") + 1) },
            Timestamp.from(now), Timestamp.from(now.minus(lease)), limit,
        )
        rows.forEach { row ->
            jdbc.update(
                "UPDATE story_chat_shares SET review_dispatched_at = ?, review_attempt = ?, review_next_attempt_at = NULL WHERE id = ?",
                Timestamp.from(now), row.attempt, row.id,
            )
        }
        return rows
    }

    /** 실행기가 받지 못한 선점은 임대를 반환한다. 재선점은 새 회차를 받는다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun release(row: ChatShareReviewRequested) {
        jdbc.update(
            "UPDATE story_chat_shares SET review_dispatched_at = NULL WHERE id = ? AND review_status = 'PENDING' AND review_attempt = ?",
            row.id, row.attempt,
        )
    }
}
