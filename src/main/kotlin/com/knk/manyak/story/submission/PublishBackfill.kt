package com.knk.manyak.story.submission

import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.SlackText
import com.knk.manyak.story.dto.PublishReviewGate
import com.knk.manyak.story.repository.StoryRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/**
 * 일괄 검수 설정(MODERATION 6-1, 6-3). 검증에 실패하면 빈 생성이 실패해 기동하지 않는다.
 * 상한은 꺼져 있어도 1 이상, 슬롯 수 미만이어야 한다. 켜면 마감이 지금부터 24시간 안에 있어야 하고 연속 실패 기준이 1 이상이어야 한다.
 */
@Component
class PublishBackfillSettings(
    @Value("\${manyak.moderation.publish-backfill.enabled:false}") val enabled: Boolean,
    @Value("\${manyak.moderation.publish-backfill.max-pending:2}") val maxPending: Int,
    @Value("\${manyak.moderation.publish-backfill.deadline:}") deadline: String,
    @Value("\${manyak.moderation.publish-backfill.failure-streak:5}") val failureStreak: Int,
    @Value("\${manyak.ai.moderation.pool-size:4}") poolSize: Int,
    clock: Clock = Clock.systemUTC(),
) {
    /** 넣기를 멈추는 시각. 꺼져 있으면 비어 있을 수 있다. */
    val deadline: Instant? = deadline.trim().takeIf(String::isNotEmpty)?.let { OffsetDateTime.parse(it).toInstant() }

    init {
        require(maxPending in 1 until poolSize) { "Publish backfill max-pending must be at least 1 and less than the moderation pool size" }
        if (enabled) {
            val until = requireNotNull(this.deadline) { "Publish backfill deadline is required when enabled" }
            require(!until.isAfter(clock.instant().plus(MAX_RUN))) { "Publish backfill deadline must be within 24 hours" }
            require(failureStreak >= 1) { "Publish backfill failure-streak must be at least 1" }
        }
    }

    private companion object { val MAX_RUN: Duration = Duration.ofHours(24) }
}

/** 채우기 작업의 DB 조회(MODERATION 4-1-15). 대상 조건은 운영 집계 쿼리 1에서 2를 뺀 것과 같다. */
@Repository
class PublishBackfillStore(private val jdbc: JdbcTemplate) {
    /** 대기 중인 일괄 검수 행. 보류는 세지 않는다. */
    fun pendingCount(): Int = jdbc.queryForObject(
        "SELECT count(*) FROM story_submissions WHERE backfill = TRUE AND status = 'PENDING' AND held_at IS NULL", Int::class.java)!!

    /** 가장 최근에 끝나거나 보류된 일괄 검수 행부터 이어진 보류 건수. 최대 [limit]건까지 본다. */
    fun heldStreak(limit: Int): Int = jdbc.query("""
        SELECT CASE WHEN held_at IS NULL THEN 0 ELSE 1 END AS held FROM story_submissions
        WHERE backfill = TRUE AND (status <> 'PENDING' OR held_at IS NOT NULL)
        ORDER BY COALESCE(held_at, decided_at) DESC, id DESC LIMIT ?
    """.trimIndent(), { rs, _ -> rs.getInt("held") == 1 }, limit).takeWhile { it }.size

    /** 대상 스토리의 내부 ID 오름차순 [limit]건. */
    fun targets(limit: Int): List<Long> =
        jdbc.queryForList("SELECT s.id FROM stories s WHERE $TARGET ORDER BY s.id LIMIT ?", Long::class.java, limit).filterNotNull()

    fun isTarget(storyId: Long): Boolean =
        jdbc.queryForObject("SELECT count(*) FROM stories s WHERE s.id = ? AND $TARGET", Int::class.java, storyId)!! > 0

    fun publicIdOf(storyId: Long): UUID? =
        jdbc.queryForList("SELECT public_id FROM stories WHERE id = ?", UUID::class.java, storyId).firstOrNull()

    private companion object {
        // 간편 제작 진행이 완성했고 발행, 공개, 미삭제, 공개 중단 표시와 공개 검수 표시가 없다.
        // 승인 제출본이 없고 승인되지 않은 행(대기, 반려, 실패인 수정본이나 공개 검수 행)도 없다. 둘을 합치면 제출본이 하나도 없다.
        const val TARGET = """s.status = 'PUBLISHED' AND s.visibility = 'PUBLIC' AND s.deleted_at IS NULL
            AND s.taken_down_at IS NULL AND s.publish_review_status IS NULL
            AND EXISTS (SELECT 1 FROM story_creation_sessions c WHERE c.story_id = s.id AND c.status = 'STORY_CREATED')
            AND NOT EXISTS (SELECT 1 FROM story_submissions m WHERE m.story_id = s.id)"""
    }
}

/**
 * 스토리 한 건의 일괄 검수 행 삽입. 스토리 행을 잠근 뒤 대상 조건을 다시 확인하므로 여러 인스턴스가 같은 스토리를 골라도
 * 한 번만 넣는다(MODERATION 5-2). 그 사이 다른 경로가 넣은 행은 미승인 유니크 인덱스가 막고 호출자가 충돌로 센다.
 */
@Service
class PublishBackfillWriter(
    private val stories: StoryRepository,
    private val store: PublishBackfillStore,
    private val publishReviews: PublishReviewService,
) {
    /** 넣었으면 참, 이미 대상이 아니면 거짓이다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun enqueue(storyId: Long): Boolean {
        val publicId = store.publicIdOf(storyId) ?: return false
        val story = stories.findByPublicIdAndDeletedAtIsNullForUpdate(publicId) ?: return false
        if (!store.isTarget(storyId)) return false
        publishReviews.acceptBackfill(story)
        return true
    }
}

/** 연속 실패 정지 알림(MODERATION 5-4-7). 보류 알림과 같은 웹훅에 한 번 보내며 웹훅이 비면 정지 로그만 남는다. */
@Component
class PublishBackfillPauseNotifier(
    private val slack: OpsSlack,
    @Value("\${manyak.slack.moderation-webhook-url:}") private val webhookUrl: String,
) {
    fun paused(heldStreak: Int) {
        if (webhookUrl.isBlank()) return
        slack.send(webhookUrl, "일괄 검수 정지", SlackText.message(SlackText.title("일괄 검수 정지 연속 보류 ${heldStreak}건", slack.mention)))
    }
}

enum class PublishBackfillState { DISABLED, PAUSED, FULL, EXHAUSTED, ENQUEUED }
enum class PublishBackfillPause { DEADLINE, CONSECUTIVE_FAILURES }
data class PublishBackfillRun(val state: PublishBackfillState, val inserted: Int = 0, val skippedConflict: Int = 0, val pendingBefore: Int = 0)

/**
 * 기존 간편 제작 공개본 일괄 검수 채우기(MODERATION 4-1-15, 결정 16, 20). 설정이 켜진 인스턴스가 주기마다 대기 중인 일괄 검수 행이
 * 상한 미만일 때만 차이만큼 넣는다. 마감과 연속 실패 정지는 DB 상태와 시각으로 판정해 재기동해도 유지된다.
 * 정지와 소진 로그는 상태가 바뀐 첫 주기에만 남긴다.
 */
@Component
class PublishBackfillJob(
    private val settings: PublishBackfillSettings,
    private val store: PublishBackfillStore,
    private val writer: PublishBackfillWriter,
    private val notifier: PublishBackfillPauseNotifier,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private var pause: PublishBackfillPause? = null
    private var exhausted = false

    @Scheduled(fixedDelayString = "\${manyak.moderation.publish-backfill.interval:60000}",
        initialDelayString = "\${manyak.moderation.publish-backfill.interval:60000}")
    fun tick() {
        if (!settings.enabled) return
        try {
            run(Instant.now())
        } catch (ex: Exception) {
            // 삽입은 스토리마다 독립 트랜잭션이라 실패한 건만 롤백된다. 다음 주기에 다시 시도한다. 예외 메시지는 남기지 않는다.
            log.warn("story_publish_backfill_failed error={}", ex.javaClass.simpleName)
        }
    }

    @Synchronized
    fun run(now: Instant): PublishBackfillRun {
        if (!settings.enabled || !PublishReviewGate.enforced) return PublishBackfillRun(PublishBackfillState.DISABLED)
        if (!now.isBefore(requireNotNull(settings.deadline))) return paused(PublishBackfillPause.DEADLINE, 0)
        val streak = store.heldStreak(settings.failureStreak)
        if (streak >= settings.failureStreak) return paused(PublishBackfillPause.CONSECUTIVE_FAILURES, streak)
        pause = null

        val pendingBefore = store.pendingCount()
        val room = settings.maxPending - pendingBefore
        if (room <= 0) return PublishBackfillRun(PublishBackfillState.FULL, pendingBefore = pendingBefore)
        val targets = store.targets(room)
        if (targets.isEmpty()) {
            if (!exhausted) log.info("story_publish_backfill_exhausted inserted=0 skipped_conflict=0 pending_before={}", pendingBefore)
            exhausted = true
            return PublishBackfillRun(PublishBackfillState.EXHAUSTED, pendingBefore = pendingBefore)
        }
        exhausted = false
        var inserted = 0
        var skipped = 0
        targets.forEach { storyId ->
            val added = try { writer.enqueue(storyId) } catch (_: DataIntegrityViolationException) { false }
            if (added) inserted++ else skipped++
        }
        log.info("story_publish_backfill_enqueued inserted={} skipped_conflict={} pending_before={}", inserted, skipped, pendingBefore)
        return PublishBackfillRun(PublishBackfillState.ENQUEUED, inserted, skipped, pendingBefore)
    }

    private fun paused(reason: PublishBackfillPause, heldStreak: Int): PublishBackfillRun {
        if (pause != reason) {
            pause = reason
            log.info("story_publish_backfill_paused reason={} held_streak={}", reason, heldStreak)
            if (reason == PublishBackfillPause.CONSECUTIVE_FAILURES) notifier.paused(heldStreak)
        }
        return PublishBackfillRun(PublishBackfillState.PAUSED)
    }
}
