package com.knk.manyak.story.submission

import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.global.observability.slack.OpsRequestContextResolver
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.dto.UpdateStoryRequest
import com.knk.manyak.story.dto.PublishReviewGate
import com.knk.manyak.story.dto.PublishReviewStatus
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.event.StoryIndexRequestedEvent
import com.knk.manyak.story.service.StoryEditService
import com.knk.manyak.story.service.StoryPublicSnapshotService
import jakarta.persistence.EntityManager
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** 공개 검수 설정(MODERATION 6-1). 기동 때 엔티티의 공개 판정이 읽는 [PublishReviewGate]에 값을 넣는다. */
@Component
class PublishReviewSettings(@Value("\${manyak.moderation.publish-review.enabled:true}") enabled: Boolean) {
    init { PublishReviewGate.enforced = enabled }
    val enabled: Boolean get() = PublishReviewGate.enforced
}

enum class PublishReviewTrigger { COMPLETION, VISIBILITY_CHANGE }
data class PublishReviewRequested(val storyPublicId: UUID, val submissionPublicId: UUID, val trigger: PublishReviewTrigger)
data class PublishReviewCompleted(val storyPublicId: UUID, val submissionPublicId: UUID, val status: SubmissionStatus, val backfill: Boolean, val visibility: StoryVisibility)
data class PublishReviewReused(val storyPublicId: UUID, val submissionPublicId: UUID)

/**
 * 간편 제작 공개 검수(MODERATION 4-1-14). 접수, 공개 범위 단독 변경, 결과 반영의 스토리 표시 전이를 한곳에 둔다.
 * 모든 진입점은 호출자가 스토리 행 잠금을 잡은 트랜잭션에 참여한다(MODERATION 5-2-1).
 */
@Service
class PublishReviewService(
    private val submissions: StorySubmissionRepository,
    private val forms: SubmissionFormAssembler,
    private val edit: StoryEditService,
    private val snapshots: StoryPublicSnapshotService,
    private val accounts: AccountQueryService,
    private val mapper: ObjectMapper,
    private val events: ApplicationEventPublisher,
    private val requestContexts: OpsRequestContextResolver,
    private val entityManager: EntityManager,
) {
    /** 간편 제작 완성 때 저장할 표시. 설정이 꺼져 있으면 표시 없이 저장한다. */
    fun initialStatus(visibility: StoryVisibility): PublishReviewStatus? = when {
        !PublishReviewGate.enforced -> null
        visibility == StoryVisibility.PUBLIC -> PublishReviewStatus.PENDING
        else -> PublishReviewStatus.REQUIRED
    }

    /** 완성 트랜잭션 끝에서 부른다. 표시가 `PENDING`일 때만 공개 검수 행을 만든다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun acceptCompleted(story: Story) {
        if (story.publishReviewStatus == PublishReviewStatus.PENDING) enqueue(story, PublishReviewTrigger.COMPLETION)
    }

    /**
     * 소유자의 공개 범위 단독 변경(STORY 4-1-17, MODERATION 4-1-14). [publishRow]는 이 스토리의 잠근 공개 검수 행이다.
     * 공개 검수 표시가 `REQUIRED`, `REJECTED`인 스토리를 공개로 바꾸면 즉시 반영하고 표시를 `PENDING`으로 바꿔 접수한다.
     * 반려 뒤 내용이 같으면 접수하지 않고 비공개로 둔 채 직전 반려를 다시 알린다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun changeVisibility(story: Story, request: UpdateStoryRequest, userId: Long, publishRow: StorySubmission?) {
        val flag = story.publishReviewStatus
        if (request.visibility != StoryVisibility.PUBLIC || (flag != PublishReviewStatus.REQUIRED && flag != PublishReviewStatus.REJECTED)) {
            edit.updateStory(story.publicId.toString(), userId, request)
            return
        }
        if (!PublishReviewGate.enforced) {
            story.publishReviewStatus = null
            publishRow?.takeIf { it.status != SubmissionStatus.PENDING }?.let { discard(it, story) }
            edit.updateStory(story.publicId.toString(), userId, request)
            return
        }
        val form = currentForm(story)
        val hash = PublishReviewContentHash.of(forms.aiInput(form), mapper)
        if (publishRow != null && publishRow.status == SubmissionStatus.REJECTED && publishRow.contentHash == hash) {
            reuseRejection(story, publishRow)
            return
        }
        publishRow?.takeIf { it.status != SubmissionStatus.PENDING }?.let { discard(it, story) }
        // 수정본 반려로 표시가 REJECTED가 된 스토리는 미승인 행이 남아 있다. 소유자가 현재 내용의 공개를 고른 것이므로
        // 그 행을 지워 미승인 유니크 인덱스를 비운다(대기 중이면 호출자가 이미 409로 거절했다).
        submissions.findFirstByStoryIdAndStatusNotAndKindNotOrderByCreatedAtDescIdDesc(story.id, SubmissionStatus.APPROVED, SubmissionKind.PUBLISH)
            ?.let { submissions.lockById(it.id) }?.takeIf { it.status != SubmissionStatus.PENDING }?.let { discard(it, story) }
        story.publishReviewStatus = PublishReviewStatus.PENDING
        edit.updateStory(story.publicId.toString(), userId, request)
        enqueue(story, PublishReviewTrigger.VISIBILITY_CHANGE, form, hash)
    }

    /**
     * 공개 검수 행의 결과 반영(MODERATION 4-1-14). 호출자가 스토리와 제출본을 잠갔고 제출본의 종료 필드는 이미 기록했다.
     * 완료 이벤트는 반려와 최종 실패는 항상, 승인은 표시가 `PENDING`이었을 때만 판정 시점의 소유 회원에게 보낸다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun decided(row: StorySubmission, story: Story, status: SubmissionStatus): StoryModerationCompleted? {
        val before = story.publishReviewStatus
        if (status == SubmissionStatus.APPROVED && row.backfill) {
            // 일괄 검수 승인은 이미 공개 중인 스토리에 아무것도 바꾸지 않고 알리지 않는다(MODERATION 4-1-15).
            // 표시가 없으므로 지울 것도 없고, 스냅샷과 색인도 그대로다. 종료 로그만 남긴다.
            events.publishEvent(PublishReviewCompleted(story.publicId, row.publicId, status, before == null, story.visibility))
            return null
        }
        if (status == SubmissionStatus.APPROVED) {
            story.publishReviewStatus = null
            snapshots.refresh(story)
        } else {
            if (story.isPubliclyVisible()) snapshots.refresh(story)
            story.publishReviewStatus = PublishReviewStatus.REJECTED
            story.visibility = StoryVisibility.PRIVATE
        }
        events.publishEvent(StoryIndexRequestedEvent(story.id))
        events.publishEvent(PublishReviewCompleted(story.publicId, row.publicId, status, before == null, story.visibility))
        if (status == SubmissionStatus.APPROVED && before != PublishReviewStatus.PENDING) return null
        return completion(row, story, status)
    }

    /** 공개 검수 표시가 있는 스토리의 수정본 반려나 실패(MODERATION 4-1-9). 표시가 `PENDING`이면 반려로 바꾸고 비공개로 둔다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun updateDeclined(story: Story) {
        if (story.publishReviewStatus != PublishReviewStatus.PENDING) return
        story.publishReviewStatus = PublishReviewStatus.REJECTED
        story.visibility = StoryVisibility.PRIVATE
        events.publishEvent(StoryIndexRequestedEvent(story.id))
    }

    private fun reuseRejection(story: Story, row: StorySubmission) {
        val now = Instant.now()
        row.attempt++
        row.decidedAt = now
        row.updatedAt = now
        completion(row, story, SubmissionStatus.REJECTED)?.let(events::publishEvent)
        events.publishEvent(PublishReviewReused(story.publicId, row.publicId))
    }

    private fun completion(row: StorySubmission, story: Story, status: SubmissionStatus): StoryModerationCompleted? {
        val owner = story.userId ?: return null
        if (accounts.statusOf(owner)?.status.let { it == null || it == UserStatus.DELETED }) return null
        return StoryModerationCompleted(owner, row.publicId.toString(), story.publicId.toString(), status, row.attempt,
            mapper.readTree(row.inputForm).path("title").asText())
    }

    /**
     * 일괄 검수 채우기(MODERATION 4-1-15). 공개 검수 표시를 바꾸지 않아 결과 전까지 공개를 유지하고 `backfill` 행만 넣는다.
     * 호출자가 스토리 행을 잠그고 대상 조건을 다시 확인했다. 접수 로그는 남기지 않고 채우기 로그가 건수를 남긴다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun acceptBackfill(story: Story): StorySubmission = enqueue(story, null, backfill = true)

    private fun enqueue(story: Story, trigger: PublishReviewTrigger?, form: ObjectNode = currentForm(story),
                        hash: String = PublishReviewContentHash.of(forms.aiInput(form), mapper), backfill: Boolean = false): StorySubmission {
        val request = requestContexts.current()
        val row = submissions.save(StorySubmission(userId = story.userId, storyId = story.id, kind = SubmissionKind.PUBLISH,
            payload = "{}", inputForm = mapper.writeValueAsString(form), contentHash = hash,
            requestPlatform = request.platform, requestCountry = request.country,
            requestLanguage = request.language, requestAppVersion = request.appVersion, backfill = backfill))
        trigger?.let { events.publishEvent(PublishReviewRequested(story.publicId, row.publicId, it)) }
        return row
    }

    /** 일괄 검수 dry run이 읽는 검수 폼(MODERATION 4-1-15). 행, 표시, 스냅샷을 바꾸지 않는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun reviewForm(story: Story): ObjectNode = currentForm(story)

    /** 현재 스토리의 수정 폼 전체(검수 폼). 현재 이미지는 복사하지 않고 현재 URL로 검수한다. */
    private fun currentForm(story: Story): ObjectNode {
        entityManager.flush()
        val current = edit.getCurrentForm(story.publicId) ?: throw PublishReviewFormUnavailableException()
        return mapper.valueToTree<ObjectNode>(current.form).apply { putNull("submission") }
    }

    /**
     * 공개 검수 경로가 기존 행을 지운다(MODERATION 4-1-14). 끝난 행(반려본, 실패본)이면 지우기 직전에 구조화 로그
     * `moderation_finished_submission_removed`를 한 줄 남긴다(MODERATION 5-4-3). 사용자 입력 원문(반려 사유 문장, 폼)과
     * 회원 식별 정보는 넣지 않고 사유 분류(`rule`)만 싣는다. 대기 행을 수정본으로 바꾸는 경우는 끝난 행이 아니라 남기지 않는다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun discard(row: StorySubmission, story: Story) {
        // 승인본은 감사용으로 남긴다(MODERATION 2-5, 3-2). 호출자는 승인되지 않은 행만 넘긴다.
        check(row.status != SubmissionStatus.APPROVED) { "승인된 제출본은 지우지 않는다" }
        if (row.status != SubmissionStatus.PENDING) {
            val rules = row.issues.map { it.rule }.filter { it.isNotBlank() }.distinct().sorted()
            log.info("moderation_finished_submission_removed story_public_id={} submission_public_id={} kind={} status={} error_code={} issue_rules={}",
                story.publicId, row.publicId, row.kind, row.status, row.errorCode, rules.joinToString(",").ifEmpty { "-" })
        }
        submissions.delete(row)
        entityManager.flush()
    }

    private companion object {
        val log = LoggerFactory.getLogger(PublishReviewService::class.java)
    }
}

/** 검수 폼을 조립할 스토리 저장값이 없다. 호출자가 IllegalArgumentException으로 다루던 동작은 그대로다. */
class PublishReviewFormUnavailableException : IllegalArgumentException("Story form is unavailable")

/**
 * 반려 재사용 판정에 쓰는 내용 해시 v1(MODERATION 4-1-14, 결정 19). AI 검수 요청에서 제출본과 스토리 식별자를 뺀 필드를
 * 키 정렬, 공백 없는 UTF-8 JSON으로 직렬화하고 `v1:`을 붙여 SHA-256 16진수 64자로 만든다.
 * 값이 없는 최상위 필드는 `null`로 싣고 빈 문자열은 그대로 구분한다. 배열 순서는 유지한다.
 */
object PublishReviewContentHash {
    const val VERSION = "v1"
    private val FIELDS = listOf("protagonistName", "title", "oneLineIntro", "description", "genres", "storySettings",
        "startSettings", "mainEvents", "characters", "thumbnailUrl")

    fun of(aiInput: JsonNode, mapper: ObjectMapper): String {
        val root = canonical(aiInput, mapper) as ObjectNode
        root.remove(listOf("submissionId", "storyId"))
        FIELDS.forEach { if (!root.has(it)) root.putNull(it) }
        val sorted = canonical(root, mapper)
        val bytes = "$VERSION:${mapper.writeValueAsString(sorted)}".toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun canonical(node: JsonNode, mapper: ObjectMapper): JsonNode = when {
        node.isObject -> mapper.createObjectNode().also { out ->
            node.properties().map { it.key }.sorted().forEach { key -> out.set(key, canonical(node.get(key), mapper)) }
        }
        node.isArray -> mapper.createArrayNode().also { out -> node.forEach { out.add(canonical(it, mapper)) } }
        node.isMissingNode -> mapper.nullNode()
        else -> node
    }
}

/** 공개 검수 운영 로그(MODERATION 5-4). 커밋 뒤에만 남겨 롤백된 접수를 기록하지 않는다. 식별자만 싣는다. */
@Component
class PublishReviewLogListener {
    private val log = LoggerFactory.getLogger(javaClass)

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun requested(event: PublishReviewRequested) =
        log.info("story_publish_review_requested story_public_id={} submission_public_id={} trigger={}",
            event.storyPublicId, event.submissionPublicId, event.trigger)

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun completed(event: PublishReviewCompleted) =
        log.info("story_publish_review_completed story_public_id={} submission_public_id={} status={} backfill={} visibility={}",
            event.storyPublicId, event.submissionPublicId, event.status, event.backfill, event.visibility)

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun reused(event: PublishReviewReused) =
        log.info("story_publish_review_reused story_public_id={} submission_public_id={}", event.storyPublicId, event.submissionPublicId)
}
