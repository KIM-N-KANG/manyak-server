package com.knk.manyak.story.submission

import com.knk.manyak.adminkit.audit.AdminAuditAction
import com.knk.manyak.adminkit.audit.AdminAuditService
import com.knk.manyak.auth.service.AccountLockService
import com.knk.manyak.global.error.ApiErrorCodes
import com.knk.manyak.global.error.CodedResponseStatusException
import com.knk.manyak.story.dto.StoryReportReason
import com.knk.manyak.story.dto.StoryReportResolution
import com.knk.manyak.story.dto.StoryStatus
import com.knk.manyak.story.dto.StoryTakedownReason
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.repository.StoryReportRepository
import com.knk.manyak.story.repository.StoryRepository
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.persistence.EntityManager
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Pattern
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** 신고 시각은 저장 정밀도(마이크로초)로 응답하고 비교한다(MODERATION 4-1-17). */
private fun Instant.micros(): Instant = truncatedTo(ChronoUnit.MICROS)

class AdminReportListRequest {
    @field:Min(1) var page: Int = 1
    @field:Min(1) @field:Max(100) var size: Int = 20
    @field:Pattern(regexp = "oldestReportedAt") var sort: String = "oldestReportedAt"
    @field:Pattern(regexp = "asc|desc") var order: String = "asc"
    val offset: Long get() = (page.toLong() - 1) * size
}

data class AdminReportedStory(
    val storyId: UUID,
    val title: String,
    val status: StoryStatus,
    val visibility: StoryVisibility,
    @field:Schema(nullable = true) val takenDownAt: Instant?,
    @field:Schema(nullable = true) val deletedAt: Instant?,
)

data class AdminReportSummary(
    val story: AdminReportedStory,
    val openReportCount: Long,
    @field:Schema(description = "미처리 신고의 사유별 수. SPAM, INAPPROPRIATE, ETC 키를 항상 싣는다")
    val reasonCounts: Map<StoryReportReason, Long>,
    val oldestReportedAt: Instant,
    @field:Schema(description = "마이크로초까지. 신고 처리의 reportedUntil로 그대로 보낸다")
    val latestReportedAt: Instant,
    val elapsedSeconds: Long,
)

data class AdminReportPage(val items: List<AdminReportSummary>, val page: Int, val size: Int, val totalElements: Long, val totalPages: Long)

data class AdminStoryReportItem(
    val reason: StoryReportReason,
    @field:Schema(nullable = true) val detail: String?,
    val reportedAt: Instant,
    @field:Schema(nullable = true) val resolution: StoryReportResolution?,
    @field:Schema(nullable = true) val resolvedAt: Instant?,
)

data class AdminStoryReports(
    val storyId: UUID,
    val story: AdminReportedStory,
    val openReportCount: Long,
    @field:Schema(nullable = true, description = "가장 최근 미처리 신고의 접수 시각. 신고 처리의 reportedUntil로 보낸다")
    val latestOpenReportedAt: Instant?,
    val reports: List<AdminStoryReportItem>,
    val truncated: Boolean,
)

data class StoryReportResolveRequest(
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    val resolution: StoryReportResolution? = null,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "관리자가 본 가장 최근 신고의 접수 시각. 마이크로초 단위로 비교")
    val reportedUntil: Instant? = null,
    @field:Schema(description = "TAKEN_DOWN일 때 필수, 다른 결과에서는 생략 또는 null")
    val takedownReasonCode: StoryTakedownReason? = null,
    @field:Schema(minLength = 1, maxLength = 100, description = "takedownReasonCode가 ETC일 때 필수, 다른 경우 생략 또는 null")
    val takedownReasonDetail: String? = null,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, minLength = 1, maxLength = 500, pattern = "(?sU).*\\S.*")
    val reason: String? = null,
)

data class StoryReportResolveResponse(
    val storyId: UUID,
    val resolution: StoryReportResolution,
    val resolvedCount: Int,
    val resolvedAt: Instant,
    val takenDown: Boolean,
    val remainingOpenCount: Long,
)

/** 관리자 신고 목록과 상세(MODERATION 4-2-16, 4-2-17). 신고 설명은 상세에서만 읽는다. */
@Repository
class StoryReportAdminStore(private val jdbc: NamedParameterJdbcTemplate) {
    fun open(query: AdminReportListRequest, now: Instant): AdminReportPage {
        val from = """FROM (SELECT story_id, COUNT(*) AS open_count,
                SUM(CASE WHEN reason = 'SPAM' THEN 1 ELSE 0 END) AS spam_count,
                SUM(CASE WHEN reason = 'INAPPROPRIATE' THEN 1 ELSE 0 END) AS inappropriate_count,
                SUM(CASE WHEN reason = 'ETC' THEN 1 ELSE 0 END) AS etc_count,
                MIN(created_at) AS oldest_at, MAX(created_at) AS latest_at
            FROM story_reports WHERE resolved_at IS NULL GROUP BY story_id) r
            JOIN stories s ON s.id = r.story_id"""
        val total = jdbc.queryForObject("SELECT COUNT(*) $from", emptyMap<String, Any>(), Long::class.java)!!
        val order = if (query.order == "desc") "DESC" else "ASC"
        val items = if (query.offset >= total) emptyList() else jdbc.query(
            """SELECT ${STORY_COLUMNS}, r.open_count, r.spam_count, r.inappropriate_count, r.etc_count, r.oldest_at, r.latest_at
            $from ORDER BY r.oldest_at $order, s.public_id ASC LIMIT :size OFFSET :offset""",
            mapOf("size" to query.size, "offset" to query.offset),
        ) { rs, _ ->
            val oldest = rs.instant("oldest_at")!!
            AdminReportSummary(story(rs), rs.getLong("open_count"), linkedMapOf(
                StoryReportReason.SPAM to rs.getLong("spam_count"),
                StoryReportReason.INAPPROPRIATE to rs.getLong("inappropriate_count"),
                StoryReportReason.ETC to rs.getLong("etc_count"),
            ), oldest, rs.instant("latest_at")!!, Duration.between(oldest, now).seconds.coerceAtLeast(0))
        }
        return AdminReportPage(items, query.page, query.size, total, (total + query.size - 1) / query.size)
    }

    fun story(storyId: UUID): Pair<Long, AdminReportedStory>? = jdbc.query(
        "SELECT s.id, $STORY_COLUMNS FROM stories s WHERE s.public_id = :id", mapOf("id" to storyId),
    ) { rs, _ -> rs.getLong("id") to story(rs) }.singleOrNull()

    fun reports(storyId: Long, limit: Int): List<AdminStoryReportItem> = jdbc.query(
        """SELECT reason, detail, created_at, resolution, resolved_at FROM story_reports
        WHERE story_id = :storyId ORDER BY created_at ASC, id ASC LIMIT :limit""",
        mapOf("storyId" to storyId, "limit" to limit),
    ) { rs, _ ->
        AdminStoryReportItem(StoryReportReason.valueOf(rs.getString("reason")), rs.getString("detail"), rs.instant("created_at")!!,
            rs.getString("resolution")?.let(StoryReportResolution::valueOf), rs.instant("resolved_at"))
    }

    fun openSummary(storyId: Long): Pair<Long, Instant?> = jdbc.query(
        "SELECT COUNT(*) AS open_count, MAX(created_at) AS latest_at FROM story_reports WHERE story_id = :storyId AND resolved_at IS NULL",
        mapOf("storyId" to storyId),
    ) { rs, _ -> rs.getLong("open_count") to rs.instant("latest_at") }.single()

    private fun story(rs: ResultSet) = AdminReportedStory(rs.getObject("public_id", UUID::class.java), rs.getString("title"),
        StoryStatus.valueOf(rs.getString("status")), StoryVisibility.valueOf(rs.getString("visibility")),
        rs.instant("taken_down_at"), rs.instant("deleted_at"))

    private fun ResultSet.instant(column: String): Instant? = getTimestamp(column)?.toInstant()?.micros()

    private companion object {
        const val STORY_COLUMNS = "s.public_id, s.title, s.status, s.visibility, s.taken_down_at, s.deleted_at"
    }
}

@Service
class StoryReportResolutionService(
    private val store: StoryReportAdminStore,
    private val stories: StoryRepository,
    private val reports: StoryReportRepository,
    private val locks: AccountLockService,
    private val takedowns: StoryTakedownService,
    private val audits: AdminAuditService,
    private val mapper: ObjectMapper,
    private val entityManager: EntityManager,
    private val clock: Clock = Clock.systemUTC(),
) {
    @Transactional(readOnly = true)
    fun open(query: AdminReportListRequest): AdminReportPage = store.open(query, clock.instant())

    @Transactional(readOnly = true)
    fun detail(storyId: UUID): AdminStoryReports {
        val (id, story) = store.story(storyId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "스토리를 찾을 수 없습니다.")
        val rows = store.reports(id, DETAIL_LIMIT + 1)
        val (openCount, latestOpen) = store.openSummary(id)
        return AdminStoryReports(storyId, story, openCount, latestOpen, rows.take(DETAIL_LIMIT), rows.size > DETAIL_LIMIT)
    }

    @Transactional
    fun resolve(adminUserId: Long, storyId: UUID, request: StoryReportResolveRequest): StoryReportResolveResponse {
        val command = validate(request)
        val candidate = stories.findByPublicId(storyId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "스토리를 찾을 수 없습니다.")
        val ownerId = candidate.userId
        entityManager.detach(candidate)
        val now = clock.instant().micros()
        // 공개 중단이면 공개 중단과 같은 순서(소유 회원, 스토리, 대기 중 제출본, 신고). 다른 결과는 스토리, 신고 순서(MODERATION 5-2-1).
        val owner = if (command.resolution == StoryReportResolution.TAKEN_DOWN && ownerId != null) locks.lock(ownerId) else null
        val story = stories.findByPublicIdForUpdate(storyId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "스토리를 찾을 수 없습니다.")
        val applied = when (command.resolution) {
            StoryReportResolution.TAKEN_DOWN -> takeDownIfNeeded(story, owner, command, now)
            StoryReportResolution.STORY_DELETED -> { if (story.deletedAt == null) notDeleted(); null }
            StoryReportResolution.NO_VIOLATION -> null
        }
        val resolved = reports.lockOpenForStoryUntil(story.id, command.reportedUntil)
        resolved.forEach { it.resolve(command.resolution, adminUserId, now) }
        reports.flush()
        val remaining = reports.countOpenForStory(story.id)
        // 감사가 마지막 DB 작업이다. 공개 중단을 새로 했으면 공개 중단 감사를 먼저 남긴다.
        applied?.let { takedowns.recordTakedown(adminUserId, story, it, command.reason, resolved.size) }
        if (resolved.isNotEmpty()) {
            audits.recordChange(adminUserId, AdminAuditAction.STORY_REPORTS_RESOLVED, story.publicId.toString(), command.reason,
                after = mapper.valueToTree(mapOf("resolution" to command.resolution, "resolvedCount" to resolved.size,
                    "reportedUntil" to command.reportedUntil, "takenDown" to (applied != null))))
        }
        return StoryReportResolveResponse(story.publicId, command.resolution, resolved.size, now, applied != null, remaining)
    }

    private fun takeDownIfNeeded(story: Story, owner: com.knk.manyak.auth.dto.AccountStatusView?, command: ResolveCommand, now: Instant): StoryTakedownApplied? {
        if (story.deletedAt != null) notTakedownable()
        if (story.takenDownAt != null) return null
        if (owner == null || !takedowns.isTakedownTarget(story, owner)) notTakedownable()
        return takedowns.applyLocked(owner, story, requireNotNull(command.takedownReasonCode), command.takedownReasonDetail, now)
    }

    private data class ResolveCommand(val resolution: StoryReportResolution, val reportedUntil: Instant,
        val takedownReasonCode: StoryTakedownReason?, val takedownReasonDetail: String?, val reason: String)

    private fun validate(request: StoryReportResolveRequest): ResolveCommand {
        val resolution = request.resolution ?: badRequest()
        val until = request.reportedUntil ?: badRequest()
        val reason = request.reason?.takeIf { it.isNotBlank() && it.length <= 500 } ?: badRequest()
        val code = request.takedownReasonCode
        val detail = request.takedownReasonDetail
        if ((resolution == StoryReportResolution.TAKEN_DOWN) != (code != null)) badRequest()
        val detailValid = if (code == StoryTakedownReason.ETC) !detail.isNullOrBlank() && detail.length <= 100 else detail == null
        if (!detailValid) badRequest()
        return ResolveCommand(resolution, until.micros(), code, detail, reason)
    }

    private fun badRequest(): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, "신고 처리 요청이 올바르지 않습니다.")
    private fun notTakedownable(): Nothing =
        throw CodedResponseStatusException(HttpStatus.CONFLICT, ApiErrorCodes.STORY_NOT_TAKEDOWNABLE, "공개 중단할 수 없는 스토리입니다.")
    private fun notDeleted(): Nothing =
        throw CodedResponseStatusException(HttpStatus.CONFLICT, ApiErrorCodes.STORY_NOT_DELETED, "삭제되지 않은 스토리입니다.")

    private companion object {
        const val DETAIL_LIMIT = 200
    }
}
