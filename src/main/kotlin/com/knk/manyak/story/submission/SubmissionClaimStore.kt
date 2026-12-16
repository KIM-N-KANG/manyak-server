package com.knk.manyak.story.submission

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant

/** 빈 실행 슬롯에 들어갈 행만 짧은 독립 트랜잭션으로 선점한다. 일괄 검수 행이 아닌 행을 먼저, 같은 값끼리는 접수 순으로 고른다(MODERATION 4-1-6). */
@Repository
class SubmissionClaimStore(private val jdbc: JdbcTemplate) {
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun claim(now: Instant, lease: Duration, limit: Int): List<SubmissionRequested> {
        if (limit <= 0) return emptyList()
        val rows = jdbc.query("""
            SELECT id, attempt, kind, backfill FROM story_submissions
            WHERE status = 'PENDING' AND held_at IS NULL
              AND (next_attempt_at IS NULL OR next_attempt_at <= ?) AND (dispatched_at IS NULL OR dispatched_at <= ?)
            ORDER BY backfill, id LIMIT ? FOR UPDATE SKIP LOCKED
        """.trimIndent(), { rs, _ ->
            SubmissionRequested(rs.getLong("id"), rs.getInt("attempt") + 1, SubmissionKind.valueOf(rs.getString("kind")), rs.getBoolean("backfill"))
        },
            Timestamp.from(now), Timestamp.from(now.minus(lease)), limit)
        rows.forEach { row -> jdbc.update("""
            UPDATE story_submissions SET dispatched_at = ?, updated_at = ?, attempt = ?, next_attempt_at = NULL WHERE id = ?
        """.trimIndent(), Timestamp.from(now), Timestamp.from(now), row.attempt, row.id) }
        return rows
    }

    /** 실행기 종료/거부로 시작하지 못한 작업은 임대를 반환한다. 재선점은 새 attempt를 받는다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun release(row: SubmissionRequested) {
        jdbc.update("""UPDATE story_submissions SET dispatched_at = NULL
            WHERE id = ? AND status = 'PENDING' AND attempt = ?""", row.id, row.attempt)
    }
}
