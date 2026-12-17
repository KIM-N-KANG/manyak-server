package com.knk.manyak.story.submission

import com.knk.manyak.adminkit.audit.AdminAuditAction
import com.knk.manyak.adminkit.audit.AdminAuditService
import com.knk.manyak.auth.dto.AccountStatusView
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.service.AccountLockService
import com.knk.manyak.story.dto.StoryReportResolution
import com.knk.manyak.story.dto.StoryTakedownReason
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.repository.StoryReportRepository
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.story.service.OfficialStoryAccount
import com.knk.manyak.story.service.StoryTakedownStateService
import com.knk.manyak.story.service.UsernameTokenRenderer
import jakarta.persistence.EntityManager
import io.swagger.v3.oas.annotations.media.Schema
import org.springframework.context.ApplicationEventPublisher
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.Instant
import java.util.UUID

data class StoryTakedownRequest(
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    val reasonCode: StoryTakedownReason,
    @field:Schema(minLength = 1, maxLength = 100, pattern = "(?sU).*\\S.*", description = "ETC일 때 필수이며 다른 사유에서는 생략 또는 null")
    val reasonDetail: String? = null,
    @field:Schema(minLength = 1, maxLength = 500, pattern = "(?sU).*\\S.*")
    val memo: String? = null,
) {
    fun validate() {
        val invalidMemo = memo != null && (memo.isBlank() || memo.length > 500)
        val invalidDetail = if (reasonCode == StoryTakedownReason.ETC)
            reasonDetail.isNullOrBlank() || reasonDetail.length > 100 else reasonDetail != null
        if (invalidMemo || invalidDetail) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "공개 중단 사유와 메모가 올바르지 않습니다.")
        }
    }
}
data class StoryTakedownResponse(
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED) val storyId: UUID,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = ["PRIVATE"]) val visibility: StoryVisibility,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED) val takedownReason: StoryTakedownReason,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED) val takedownReasonDetail: String?,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED) val takenDownAt: Instant,
)
data class StoryTakenDown(val userId: Long, val storyId: UUID, val title: String, val reasonCode: StoryTakedownReason,
    val reasonDetail: String?, val takenDownAt: Instant) {
    val messageId: String get() = "story-taken-down:$storyId:${takenDownAt.toEpochMilli()}"
    val reason: String get() = if (reasonCode == StoryTakedownReason.ETC) requireNotNull(reasonDetail) else reasonCode.displayName
}
data class StoryTakenDownRecorded(val storyId: UUID, val reasonCode: StoryTakedownReason, val previousVisibility: StoryVisibility,
    val failedSubmissionId: UUID?, val notified: Boolean)
data class StoryTakedownCleared(val storyId: UUID, val submissionId: UUID, val visibility: StoryVisibility)

/** 잠근 스토리에 공개 중단을 적용한 결과. 감사와 기록 이벤트는 호출자가 마지막에 남긴다. */
data class StoryTakedownApplied(val event: StoryTakenDown, val previousVisibility: StoryVisibility,
    val failedSubmissionId: UUID?, val notified: Boolean)

@Service
class StoryTakedownService(
    private val stories: StoryRepository,
    private val locks: AccountLockService,
    private val submissions: StorySubmissionRepository,
    private val official: OfficialStoryAccount,
    private val state: StoryTakedownStateService,
    private val reports: StoryReportRepository,
    private val audits: AdminAuditService,
    private val mapper: ObjectMapper,
    private val events: ApplicationEventPublisher,
    private val entityManager: EntityManager,
    private val clock: Clock = Clock.systemUTC(),
) {
    @Transactional
    fun takeDown(adminUserId: Long, storyId: UUID, request: StoryTakedownRequest): StoryTakedownResponse {
        request.validate()
        val candidate = stories.findByPublicId(storyId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "스토리를 찾을 수 없습니다.")
        val ownerId = candidate.userId ?: conflict()
        entityManager.detach(candidate)
        // 결과 반영·소유자 수정·탈퇴와 같은 순서. 대상 상태는 잠금을 얻은 뒤 다시 읽는다.
        val owner = locks.lock(ownerId) ?: conflict()
        val story = stories.findByPublicIdForUpdate(storyId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "스토리를 찾을 수 없습니다.")
        if (!isTakedownTarget(story, owner)) conflict()
        val now = clock.instant()
        val applied = applyLocked(owner, story, request.reasonCode, request.reasonDetail, now)
        // 대기 중 제출본 다음 순서로 그 스토리의 미처리 신고를 모두 공개 중단으로 종결한다(MODERATION 4-1-13, 결정 21).
        val resolved = reports.lockOpenForStory(story.id)
        resolved.forEach { it.resolve(StoryReportResolution.TAKEN_DOWN, adminUserId, now) }
        reports.flush()
        recordTakedown(adminUserId, story, applied, request.memo, resolved.size)
        return StoryTakedownResponse(story.publicId, story.visibility, request.reasonCode, request.reasonDetail, now)
    }

    /** 공개 중단 대상: 소유 회원이 있고 공식 계정 소유가 아니며 삭제되지 않았고 공개 중단 표시가 없는 스토리. 잠근 뒤 판정한다. */
    fun isTakedownTarget(story: Story, owner: AccountStatusView): Boolean =
        story.deletedAt == null && story.takenDownAt == null && story.userId == owner.id && owner.id != official.officialUserId()

    /**
     * 잠근 소유 회원과 스토리에 공개 중단을 적용하고 대기 중 제출본을 실패로 끝낸다. 호출자는 [isTakedownTarget]을 먼저 확인하고,
     * 신고 종결 같은 남은 변경 뒤에 [recordTakedown]을 마지막으로 부른다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun applyLocked(owner: AccountStatusView, story: Story, reasonCode: StoryTakedownReason, reasonDetail: String?, now: Instant): StoryTakedownApplied {
        val previous = story.visibility
        state.apply(story, reasonCode, reasonDetail, now)
        val pending = submissions.lockPendingForStory(story.id)
        pending.forEach {
            it.status = SubmissionStatus.FAILED
            it.errorCode = "STORY_TAKEN_DOWN"
            it.decidedAt = now
            it.updatedAt = now
            it.retryCount = 0
            it.nextAttemptAt = null
            it.heldAt = null
            it.holdReason = null
            it.dispatchedAt = null
        }
        val notified = owner.status != UserStatus.DELETED
        val event = StoryTakenDown(owner.id, story.publicId, UsernameTokenRenderer.render(story.title, story.protagonistName),
            reasonCode, reasonDetail, now)
        if (notified) events.publishEvent(event)
        return StoryTakedownApplied(event, previous, pending.firstOrNull()?.publicId, notified)
    }

    /** 공개 중단 감사와 기록 이벤트. 감사는 마지막 DB 작업이며 처리자의 권한도 재검사한다. 실패하면 변경 전체가 롤백된다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun recordTakedown(adminUserId: Long, story: Story, applied: StoryTakedownApplied, memo: String?, resolvedReportCount: Int) {
        val event = applied.event
        audits.recordChange(adminUserId, AdminAuditAction.STORY_TAKEN_DOWN, story.publicId.toString(), event.reason,
            mapper.valueToTree(mapOf("visibility" to applied.previousVisibility)), mapper.valueToTree(mapOf(
                "visibility" to story.visibility, "takedownReason" to event.reasonCode,
                "takedownReasonDetail" to event.reasonDetail, "takenDownAt" to event.takenDownAt, "memo" to memo,
                "resolvedReportCount" to resolvedReportCount)))
        events.publishEvent(StoryTakenDownRecorded(story.publicId, event.reasonCode, applied.previousVisibility,
            applied.failedSubmissionId, applied.notified))
    }
    private fun conflict(): Nothing = throw ResponseStatusException(HttpStatus.CONFLICT, "공개 중단할 수 없는 스토리입니다.")
}
