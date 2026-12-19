package com.knk.manyak.story.submission

import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.SlackText
import com.knk.manyak.story.dto.PublishReviewGate
import com.knk.manyak.story.repository.StoryRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.task.TaskRejectedException
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.client.RestClientResponseException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * 일괄 검수 설정(MODERATION 6-1, 6-3). 검증에 실패하면 빈 생성이 실패해 기동하지 않는다.
 * 상한은 꺼져 있어도 1 이상, 슬롯 수 미만이어야 한다. 켜면 마감이 지금부터 24시간 안에 있어야 하고 연속 실패 기준이 1 이상이어야 한다.
 *
 * [enqueueFailureLimit]는 이 인스턴스에서 삽입이 실패해 건너뛰는 스토리 수의 상한이다(꺼져 있어도 1 이상). 기본 20은 주기마다
 * 많아야 상한(슬롯 수 미만, 기본 2)건을 시도하므로 열 주기 넘게 실패가 이어져야 닿는 값이다. 대상이 되는 기존 공개본 수에 비해
 * 20건 실패는 데이터 한두 건이 아니라 버그 신호로 본다. 대상 조회에 실패 ID를 바인드 변수로 넘기므로 쿼리 크기도 이 값으로 묶인다.
 *
 * [targetIds]는 대상을 제한하는 스토리 공개 식별자 목록이다(KNK-2507). 켜졌을 때 목록이 비었거나, 쉼표로 나눈 항목 하나라도
 * 표준 UUID 형식이 아니거나(빈 항목 포함), [MAX_TARGETS]개를 넘으면 null이고 작업은 아무것도 넣지 않고 멈춘다. 목록 없이
 * 전체 대상으로 넘어가는 경로는 없다. 기동은 막지 않아 다른 설정 반영을 되돌리지 않는다.
 * [dryRun]은 기본 꺼짐이다. 켜면 행을 넣지 않고 판정과 카테고리만 로그와 지표로 남긴다.
 */
@Component
class PublishBackfillSettings(
    @Value("\${manyak.moderation.publish-backfill.enabled:false}") val enabled: Boolean,
    @Value("\${manyak.moderation.publish-backfill.max-pending:2}") val maxPending: Int,
    @Value("\${manyak.moderation.publish-backfill.deadline:}") deadline: String,
    @Value("\${manyak.moderation.publish-backfill.failure-streak:5}") val failureStreak: Int,
    @Value("\${manyak.ai.moderation.pool-size:4}") poolSize: Int,
    clock: Clock = Clock.systemUTC(),
    @Value("\${manyak.moderation.publish-backfill.enqueue-failure-limit:20}") val enqueueFailureLimit: Int = 20,
    @Value("\${manyak.moderation.publish-backfill.target-story-ids:}") targetStoryIds: String = "",
    @Value("\${manyak.moderation.publish-backfill.dry-run:false}") val dryRun: Boolean = false,
) {
    /** 넣기를 멈추는 시각. 꺼져 있으면 비어 있을 수 있다. */
    val deadline: Instant? = deadline.trim().takeIf(String::isNotEmpty)?.let { OffsetDateTime.parse(it).toInstant() }

    /** 대상 스토리 공개 식별자. 비었거나 형식이 틀리면 null이다. */
    val targetIds: Set<UUID>? = parseTargets(targetStoryIds)

    init {
        require(maxPending in 1 until poolSize) { "Publish backfill max-pending must be at least 1 and less than the moderation pool size" }
        require(enqueueFailureLimit >= 1) { "Publish backfill enqueue-failure-limit must be at least 1" }
        if (enabled) {
            val until = requireNotNull(this.deadline) { "Publish backfill deadline is required when enabled" }
            require(!until.isAfter(clock.instant().plus(MAX_RUN))) { "Publish backfill deadline must be within 24 hours" }
            require(failureStreak >= 1) { "Publish backfill failure-streak must be at least 1" }
        }
    }

    companion object {
        private val MAX_RUN: Duration = Duration.ofHours(24)
        /** 대상 목록 상한. 바인드 변수 수를 묶는다. */
        const val MAX_TARGETS = 100
        private val UUID_FORMAT = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        fun parseTargets(raw: String): Set<UUID>? {
            if (raw.isBlank()) return null
            val items = raw.split(',').map(String::trim)
            if (items.size > MAX_TARGETS || items.any { !UUID_FORMAT.matches(it) }) return null
            return items.map(UUID::fromString).toSet()
        }
    }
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

    /**
     * 대상 스토리의 내부 ID 오름차순 [limit]건. [skip]은 이 인스턴스에서 삽입이 실패해 건너뛰는 스토리이고 크기가 실패 상한으로
     * 묶여(기본 20) 바인드 변수도 그만큼만 는다. 정렬 커서(마지막 실패 ID 다음부터)는 쓰지 않는다. 커서 아래에서 다시 대상이 된
     * 스토리(충돌로 건너뛴 뒤 남의 행이 지워진 경우 등)를 이 인스턴스가 끝까지 놓치기 때문이다.
     */
    fun targets(ids: Set<UUID>, limit: Int, skip: Collection<Long> = emptyList()): List<Long> {
        require(ids.isNotEmpty()) { "Publish backfill target ids are required" }
        val excluded = if (skip.isEmpty()) "" else " AND s.id NOT IN (${skip.joinToString(",") { "?" }})"
        return jdbc.queryForList("SELECT s.id FROM stories s WHERE $TARGET${among(ids)}$excluded ORDER BY s.id LIMIT ?", Long::class.java,
            *(ids.map { it as Any } + skip.map { it as Any } + limit).toTypedArray()).filterNotNull()
    }

    /** 행 잠금 뒤 재확인. 대상 목록 밖이면 거짓이다. */
    fun isTarget(storyId: Long, ids: Set<UUID>): Boolean {
        require(ids.isNotEmpty()) { "Publish backfill target ids are required" }
        return jdbc.queryForObject("SELECT count(*) FROM stories s WHERE s.id = ? AND $TARGET${among(ids)}", Int::class.java,
            *(listOf<Any>(storyId) + ids).toTypedArray())!! > 0
    }

    private fun among(ids: Set<UUID>) = " AND s.public_id IN (${ids.joinToString(",") { "?" }})"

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
    /** 넣었으면 참, 이미 대상이 아니거나 [targetIds] 밖이면 거짓이다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun enqueue(storyId: Long, targetIds: Set<UUID>): Boolean {
        val publicId = store.publicIdOf(storyId) ?: return false
        val story = stories.findByPublicIdAndDeletedAtIsNullForUpdate(publicId) ?: return false
        if (!store.isTarget(storyId, targetIds)) return false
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

/**
 * dry run 한 건의 AI 입력(KNK-2507). 읽기 전용 트랜잭션에서 대상 조건과 목록을 다시 확인하고 일괄 검수 행과 같은 검수 폼으로 만든다.
 * 행을 넣지 않으므로 제출본 식별자는 이번 호출에만 쓰는 새 UUID다.
 */
@Service
class PublishBackfillDryRunInputs(
    private val stories: StoryRepository,
    private val store: PublishBackfillStore,
    private val publishReviews: PublishReviewService,
    private val images: SubmissionImages,
) {
    @Transactional(readOnly = true)
    fun input(storyId: Long, targetIds: Set<UUID>): JsonNode? {
        if (!store.isTarget(storyId, targetIds)) return null
        val story = stories.findById(storyId).orElse(null) ?: return null
        return images.previewInput(publishReviews.reviewForm(story), UUID.randomUUID(), story.publicId)
    }
}

/**
 * 일괄 검수 dry run 한 건(KNK-2507, MODERATION 4-1-15). 같은 검수 폼과 AI 호출로 판정만 받아 로그와 지표로 남긴다.
 * 스토리, 제출본, 공개 스냅샷, 색인, 알림을 바꾸지 않는다. 로그에는 공개 식별자, 판정, 카테고리, 오류 코드만 싣고 사유 문장과
 * 스토리 내용은 싣지 않는다. 실패는 다시 시도하지 않는다(재기동하면 한 번 더 본다).
 */
@Component
class PublishBackfillDryRunner(
    private val inputs: PublishBackfillDryRunInputs,
    private val client: StoryModerationClient,
    private val store: PublishBackfillStore,
    private val meters: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun review(storyId: Long, targetIds: Set<UUID>) {
        val publicId = store.publicIdOf(storyId)
        try {
            val input = inputs.input(storyId, targetIds) ?: return
            val result = client.moderate(input).validated(input)
            val rules = result.issues.map { it.rule }.filter { it.isNotBlank() }.distinct().sorted()
            val outcome = if (result.errorCode != null) FAILED else result.decision
            log.info("story_publish_backfill_dry_run story_public_id={} decision={} rules={} error_code={} image_error_codes={}",
                publicId, result.decision, rules.joinToString(",").ifEmpty { "-" }, result.errorCode ?: "-",
                result.imageErrors.map { it.errorCode }.distinct().sorted().joinToString(",").ifEmpty { "-" })
            meters.counter(DRY_RUN, "decision", outcome).increment()
            rules.forEach { meters.counter(DRY_RUN_RULES, "rule", it).increment() }
        } catch (ex: Exception) {
            // 예외 메시지에는 입력이나 응답 본문이 섞일 수 있어 타입과 상태 코드만 남긴다.
            log.warn("story_publish_backfill_dry_run_failed story_public_id={} error={} status={}",
                publicId, ex.javaClass.simpleName, (ex as? RestClientResponseException)?.statusCode?.value())
            meters.counter(DRY_RUN, "decision", FAILED).increment()
        }
    }

    companion object {
        /** dry run 판정 건수(태그 `decision` = APPROVED, REJECTED, FAILED). 오류 코드가 있는 응답과 예외는 FAILED다. */
        const val DRY_RUN = "story.publish_backfill.dry_run"
        /** dry run 반려 카테고리별 스토리 수(태그 `rule`). 한 스토리에 같은 카테고리가 여러 칸이면 1로 센다. */
        const val DRY_RUN_RULES = "story.publish_backfill.dry_run_rules"
        private const val FAILED = "FAILED"
    }
}

enum class PublishBackfillState { DISABLED, PAUSED, FULL, EXHAUSTED, ENQUEUED, DRY_RUN }
enum class PublishBackfillPause { DEADLINE, CONSECUTIVE_FAILURES, ENQUEUE_FAILURE_LIMIT, INVALID_TARGET_IDS }
data class PublishBackfillRun(val state: PublishBackfillState, val inserted: Int = 0, val skippedConflict: Int = 0, val pendingBefore: Int = 0,
                              val failed: Int = 0, val dryRunStarted: Int = 0)

/**
 * 기존 간편 제작 공개본 일괄 검수 채우기(MODERATION 4-1-15, 결정 16, 20). 설정이 켜진 인스턴스가 주기마다 대기 중인 일괄 검수 행이
 * 상한 미만일 때만 차이만큼 넣는다. 마감과 연속 실패 정지는 DB 상태와 시각으로 판정해 재기동해도 유지된다.
 * 정지와 소진 로그는 상태가 바뀐 첫 주기에만 남긴다.
 *
 * 한 스토리의 삽입이 DB 장애가 아닌 예외로 실패하면 지표를 남기고 그 스토리를 이 인스턴스에서 기억해 다음 대상으로 넘어간다.
 * 대상은 내부 ID 오름차순이라 기억하지 않으면 매 주기 같은 스토리에서 멈춘다. 스토리 데이터가 원인인 예외([dataCaused], 폼 저장값
 * 없음과 JSON 변환 실패)는 경고로, 그 밖의 예외는 버그일 수 있어 메시지를 뺀 스택과 함께 ERROR로 남기고 지표 태그 `cause`로 나눈다.
 * DB 표시 대신 메모리에 두어 마이그레이션이 없고, 인스턴스마다 한 번씩, 재기동 뒤 한 번 다시 시도한다. 기억한 스토리가 실패
 * 상한에 닿으면 더 넣지 않고 멈춘다(정지 사유 ENQUEUE_FAILURE_LIMIT, 재기동 전까지 유지). 실패가 많으면 버그 신호라 계속 돌지 않는다.
 * 삽입 실패는 행이 없어 연속 실패 정지(최근 끝나거나 보류된 행) 판정에 들어가지 않는다(4-1-15). DB 장애는 모든 스토리를
 * 건너뛰게 만들지 않도록 주기를 끝내고 다음 주기에 다시 한다.
 */
@Component
class PublishBackfillJob(
    private val settings: PublishBackfillSettings,
    private val store: PublishBackfillStore,
    private val writer: PublishBackfillWriter,
    private val notifier: PublishBackfillPauseNotifier,
    private val meters: MeterRegistry,
    private val dryRunner: PublishBackfillDryRunner,
    @Qualifier("storyModerationExecutor") private val executor: Executor,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private var pause: PublishBackfillPause? = null
    private var exhausted = false
    private val failedStories = mutableSetOf<Long>()
    private val dryRunDone: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val dryRunInFlight: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** 이 인스턴스가 삽입 실패로 건너뛰는 스토리 수. 실패 상한을 넘지 않는다. */
    val excludedStories: Int get() = failedStories.size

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
        // 목록이 비었거나 형식이 틀리면 아무것도 넣지 않는다. 전체 대상으로 넘어가지 않는다.
        val targetIds = settings.targetIds ?: return paused(PublishBackfillPause.INVALID_TARGET_IDS, 0)
        if (settings.dryRun) return dryRun(targetIds)
        if (failedStories.size >= settings.enqueueFailureLimit) return paused(PublishBackfillPause.ENQUEUE_FAILURE_LIMIT, 0)
        val streak = store.heldStreak(settings.failureStreak)
        if (streak >= settings.failureStreak) return paused(PublishBackfillPause.CONSECUTIVE_FAILURES, streak)
        pause = null

        val pendingBefore = store.pendingCount()
        val room = settings.maxPending - pendingBefore
        if (room <= 0) return PublishBackfillRun(PublishBackfillState.FULL, pendingBefore = pendingBefore)
        val targets = store.targets(targetIds, room, failedStories)
        if (targets.isEmpty()) {
            if (!exhausted) log.info("story_publish_backfill_exhausted inserted=0 skipped_conflict=0 pending_before={}", pendingBefore)
            exhausted = true
            return PublishBackfillRun(PublishBackfillState.EXHAUSTED, pendingBefore = pendingBefore)
        }
        exhausted = false
        var inserted = 0
        var skipped = 0
        var failed = 0
        for (storyId in targets) {
            val added = try {
                writer.enqueue(storyId, targetIds)
            } catch (_: DataIntegrityViolationException) {
                false
            } catch (ex: DataAccessException) {
                throw ex
            } catch (ex: Exception) {
                failed(storyId, ex)
                failed++
                if (failedStories.size >= settings.enqueueFailureLimit) {
                    paused(PublishBackfillPause.ENQUEUE_FAILURE_LIMIT, 0)
                    return PublishBackfillRun(PublishBackfillState.PAUSED, inserted, skipped, pendingBefore, failed)
                }
                continue
            }
            if (added) inserted++ else skipped++
        }
        log.info("story_publish_backfill_enqueued inserted={} skipped_conflict={} pending_before={}", inserted, skipped, pendingBefore)
        return PublishBackfillRun(PublishBackfillState.ENQUEUED, inserted, skipped, pendingBefore, failed)
    }

    /**
     * dry run 주기. 행을 넣지 않으므로 대상 조건이 바뀌지 않아 이 인스턴스가 본 스토리를 메모리에 기억해 다시 부르지 않는다.
     * 동시에 도는 AI 호출은 상한을 넘지 않고 검수 실행 풀에서 돈다(스케줄러 스레드를 AI 왕복 동안 붙잡지 않는다).
     */
    private fun dryRun(targetIds: Set<UUID>): PublishBackfillRun {
        val inFlight = dryRunInFlight.size
        val remaining = store.targets(targetIds, targetIds.size).filter { it !in dryRunDone && it !in dryRunInFlight }
        if (remaining.isEmpty()) {
            if (inFlight > 0) return PublishBackfillRun(PublishBackfillState.FULL, pendingBefore = inFlight)
            if (!exhausted) log.info("story_publish_backfill_exhausted inserted=0 skipped_conflict=0 pending_before=0")
            exhausted = true
            return PublishBackfillRun(PublishBackfillState.EXHAUSTED)
        }
        exhausted = false
        val room = settings.maxPending - inFlight
        if (room <= 0) return PublishBackfillRun(PublishBackfillState.FULL, pendingBefore = inFlight)
        var started = 0
        for (storyId in remaining.take(room)) {
            dryRunInFlight += storyId
            try {
                executor.execute {
                    try { dryRunner.review(storyId, targetIds) } finally { dryRunDone += storyId; dryRunInFlight -= storyId }
                }
                started++
            } catch (_: TaskRejectedException) {
                // 실행 슬롯이 다 찼다. 다음 주기에 다시 고른다.
                dryRunInFlight -= storyId
                break
            }
        }
        log.info("story_publish_backfill_dry_run_started started={} in_flight_before={}", started, inFlight)
        return PublishBackfillRun(PublishBackfillState.DRY_RUN, pendingBefore = inFlight, dryRunStarted = started)
    }

    private fun failed(storyId: Long, ex: Exception) {
        failedStories += storyId
        val error = ex.javaClass.simpleName
        val publicId = store.publicIdOf(storyId)
        // 공개 식별자와 예외 타입만 남긴다. 예외 메시지에는 스토리 내용이 섞일 수 있어 스택에서도 뺀다.
        if (dataCaused(ex)) {
            log.warn("story_publish_backfill_enqueue_failed story_public_id={} cause={} error={}", publicId, CAUSE_DATA, error)
        } else {
            log.error("story_publish_backfill_enqueue_failed story_public_id={} cause={} error={}", publicId, CAUSE_UNEXPECTED, error,
                PublishBackfillFailureTrace.of(ex))
        }
        meters.counter(ENQUEUE_FAILURES, "cause", if (dataCaused(ex)) CAUSE_DATA else CAUSE_UNEXPECTED, "error", error).increment()
    }

    /**
     * 스토리 데이터가 원인인 삽입 실패. 일괄 경로(행 잠금, 대상 재확인, 폼 조립, 해시, 행 저장)에서 데이터 때문에 나는 예외는
     * 폼 저장값 없음과 저장값의 JSON 변환 실패뿐이다. 값이 열 제약을 넘으면 DataIntegrityViolationException으로 충돌에 센다.
     */
    private fun dataCaused(ex: Exception) = ex is PublishReviewFormUnavailableException || ex is JacksonException

    companion object {
        /** 스토리 단위 삽입 실패 건수(태그 `cause` = data 또는 unexpected, `error` = 예외 클래스 이름). */
        const val ENQUEUE_FAILURES = "story.publish_backfill.enqueue_failures"
        /** 삽입 실패 상한에 닿아 멈춘 횟수. 정지 상태로 바뀔 때 한 번 센다. */
        const val ENQUEUE_FAILURE_LIMIT_REACHED = "story.publish_backfill.enqueue_failure_limit_reached"
        private const val CAUSE_DATA = "data"
        private const val CAUSE_UNEXPECTED = "unexpected"
    }

    private fun paused(reason: PublishBackfillPause, heldStreak: Int): PublishBackfillRun {
        if (pause != reason) {
            pause = reason
            if (reason == PublishBackfillPause.ENQUEUE_FAILURE_LIMIT) {
                log.error("story_publish_backfill_paused reason={} failed_stories={} limit={}", reason, failedStories.size, settings.enqueueFailureLimit)
                meters.counter(ENQUEUE_FAILURE_LIMIT_REACHED).increment()
            } else if (reason == PublishBackfillPause.INVALID_TARGET_IDS) {
                // 설정 값 자체는 남기지 않는다.
                log.error("story_publish_backfill_paused reason={}", reason)
            } else {
                log.info("story_publish_backfill_paused reason={} held_streak={}", reason, heldStreak)
            }
            if (reason == PublishBackfillPause.CONSECUTIVE_FAILURES) notifier.paused(heldStreak)
        }
        return PublishBackfillRun(PublishBackfillState.PAUSED)
    }
}

/**
 * 메시지를 뺀 스택 사본. 원래 예외 타입 이름을 메시지 자리에 두고 스택과 원인 사슬(최대 [MAX_DEPTH]단계)만 옮긴다.
 * 예외 메시지에는 스토리 내용이나 SQL 값이 섞일 수 있어 로그에 남기지 않는다.
 */
class PublishBackfillFailureTrace private constructor(type: String, cause: Throwable?) : RuntimeException(type, cause, false, true) {
    companion object {
        private const val MAX_DEPTH = 8

        fun of(ex: Throwable, depth: Int = 0): PublishBackfillFailureTrace {
            val cause = ex.cause?.takeIf { depth < MAX_DEPTH && it !== ex }?.let { of(it, depth + 1) }
            return PublishBackfillFailureTrace(ex.javaClass.name, cause).also { it.stackTrace = ex.stackTrace }
        }
    }
}
