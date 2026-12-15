package com.knk.manyak.story.submission

import com.knk.manyak.global.observability.slack.OpsRequestContext
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.service.AccountLockService
import com.knk.manyak.global.observability.MdcTaskDecorator
import com.knk.manyak.story.dto.CreateGeneralStoryRequest
import com.knk.manyak.story.dto.UpdateStoryRequest
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.story.service.GeneralStoryCreationService
import com.knk.manyak.story.service.StoryEditService
import jakarta.persistence.EntityManager
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.util.concurrent.Executor

@Configuration
class ModerationExecutionConfig {
    @Bean("storyModerationExecutor")
    fun executor(@Value("\${manyak.ai.moderation.pool-size:4}") poolSize: Int): Executor = ThreadPoolTaskExecutor().apply {
        corePoolSize = poolSize
        maxPoolSize = poolSize
        queueCapacity = 0
        setThreadNamePrefix("story-moderation-")
        setTaskDecorator(MdcTaskDecorator())
        initialize()
    }
}

/** AI 왕복은 트랜잭션 밖. DB 실패는 PENDING을 남겨 회수 대상으로 둔다. */
@Component
class SubmissionExecutor(
    private val transactions: SubmissionTransactions,
    private val client: StoryModerationClient,
    private val images: SubmissionImages,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    fun run(event: SubmissionRequested) {
        try {
            val work = transactions.start(event.id, event.attempt) ?: return
            val result = try {
                val input = images.prepare(work) { source, destination -> transactions.recordCopy(event.id, event.attempt, source, destination) } ?: return
                client.moderate(input).validated(input)
            } catch (ex: org.springframework.dao.DataAccessException) {
                throw ex // 복사 결과 저장 장애도 PENDING 임대를 남겨 재선점한다.
            } catch (ex: Exception) {
                // 예외 자체를 넘기지 않아 입력·URL·응답 본문이 로그에 포함되지 않게 한다.
                log.warn("moderation_execution_failed submission={} attempt={} error={} status={}",
                    event.id, event.attempt, ex.javaClass.simpleName, (ex as? RestClientResponseException)?.statusCode?.value())
                transactions.fail(event.id, event.attempt, "MODERATION_UNAVAILABLE",
                    retryAllowed = (ex as? InvalidModerationResponse)?.retryAllowed ?: true)
                return
            }
            try { transactions.finish(event.id, event.attempt, result) }
            catch (_: ResponseStatusException) { transactions.fail(event.id, event.attempt, "APPLY_FAILED") }
            catch (_: IllegalArgumentException) { transactions.fail(event.id, event.attempt, "APPLY_FAILED") }
        } catch (ex: Exception) {
            // 입력·URL·예외 메시지는 기록하지 않는다. DB 장애라면 커밋이 롤백되어 회수 가능하다.
            log.warn("moderation_execution_deferred submission={} attempt={} error={}", event.id, event.attempt, ex.javaClass.simpleName)
        }
    }
}

@Service
class SubmissionTransactions(
    private val submissions: StorySubmissionRepository,
    private val stories: StoryRepository,
    private val locks: AccountLockService,
    private val creation: GeneralStoryCreationService,
    private val edit: StoryEditService,
    private val forms: SubmissionFormAssembler,
    private val mapper: ObjectMapper,
    private val events: ApplicationEventPublisher,
    private val entityManager: EntityManager,
    private val images: SubmissionImages,
    private val retries: SubmissionRetryPolicy,
    private val takedowns: com.knk.manyak.story.service.StoryTakedownStateService,
    private val publishReviews: PublishReviewService,
) {
    @Transactional
    fun start(id: Long, attempt: Int): SubmissionWork? {
        val row = pending(id, attempt) ?: return null
        return SubmissionWork(mapper.readTree(row.inputForm), row.imageCopies, row.publicId,
            if (row.kind != SubmissionKind.CREATE) stories.findById(requireNotNull(row.storyId)).orElseThrow().publicId else null)
    }

    @Transactional
    fun recordCopy(id: Long, attempt: Int, source: String, destination: String): String? {
        val row = pending(id, attempt) ?: return null
        val chosen = row.imageCopies[source] ?: destination
        row.imageCopies = row.imageCopies + (source to chosen)
        return chosen
    }

    @Transactional
    fun finish(id: Long, attempt: Int, result: ModerationResult) {
        val row = pending(id, attempt) ?: return
        if (result.errorCode != null) {
            if (retries.isTransient(result.errorCode, result.issues, result.imageErrors)) {
                defer(row, result.errorCode)
                return
            }
            decide(row, SubmissionStatus.FAILED, result.issues, result.errorCode, result.imageErrors.map { SubmissionImageError(it.path, it.errorCode) })
        } else if (result.decision == "REJECTED") {
            decide(row, SubmissionStatus.REJECTED, result.issues, null)
        } else if (row.kind == SubmissionKind.PUBLISH) {
            decide(row, SubmissionStatus.APPROVED, emptyList(), null)
        } else {
            val approvedUrls = images.approvedUrls(SubmissionWork(mapper.readTree(row.inputForm), row.imageCopies, row.publicId))
            if (row.kind == SubmissionKind.CREATE) {
                val created = creation.createGeneralStory(mapper.readValue(row.payload, CreateGeneralStoryRequest::class.java), row.memberId, approvedUrls)
                row.storyId = stories.findByPublicIdAndDeletedAtIsNull(java.util.UUID.fromString(created.id))!!.id
            } else {
                val story = stories.findById(requireNotNull(row.storyId)).orElseThrow()
                val request = mapper.readValue(row.payload, UpdateStoryRequest::class.java)
                // 반려 이후 개별 삭제된 이미지는 검증·폼에서 제외했으므로 적용도 같은 집합을 사용한다.
                val approvedForm = mapper.readTree(row.inputForm)
                val effective = request.copy(characters = request.characters?.mapIndexed { index, character ->
                    val kept = approvedForm.path("characters").path(index).path("images").mapNotNull { it.path("id").takeUnless { id -> id.isNull || id.isMissingNode }?.asText() }.toSet()
                    character.copy(images = character.images?.filter { it.id == null || it.id in kept })
                })
                val cleared = takedowns.clear(story)
                // 공개 검수 표시가 있는 스토리의 수정 승인은 표시를 지운다. 공개 범위는 요청 원본을 따른다(MODERATION 4-1-9).
                story.publishReviewStatus = null
                edit.updateStory(story.publicId.toString(), row.memberId, effective, approvedUrls)
                if (cleared) events.publishEvent(StoryTakedownCleared(story.publicId, row.publicId, story.visibility))
            }
            entityManager.flush()
            decide(row, SubmissionStatus.APPROVED, emptyList(), null)
        }
    }

    @Transactional
    fun fail(id: Long, attempt: Int, code: String, retryAllowed: Boolean = true) {
        val row = pending(id, attempt) ?: return
        if (retryAllowed && retries.isTransient(code)) defer(row, code)
        else decide(row, SubmissionStatus.FAILED, emptyList(), code)
    }

    private fun pending(id: Long, attempt: Int): StorySubmission? {
        val candidate = submissions.findById(id).orElse(null) ?: return null
        val userId = candidate.userId
        val storyId = candidate.storyId
        val publish = candidate.kind == SubmissionKind.PUBLISH
        entityManager.detach(candidate)
        // 회원 탈퇴와 직렬화한 뒤 스토리 → 제출본 → 인물 순으로 잠근다.
        // 공개 검수는 소유 회원을 잠그지 않고 계정 상태로 거르지 않는다. 스토리가 삭제됐을 때만 반영하지 않는다(MODERATION 4-1-14).
        if (!publish) {
            val user = locks.lock(requireNotNull(userId)) ?: return null
            if (user.status == UserStatus.DELETED) return null
        }
        if (storyId != null) {
            val story = stories.findById(storyId).orElse(null) ?: return null
            entityManager.detach(story)
            if (stories.findByPublicIdAndDeletedAtIsNullForUpdate(story.publicId) == null) return null
        }
        return submissions.lockById(id)?.takeIf { it.status == SubmissionStatus.PENDING && it.attempt == attempt && it.nextAttemptAt == null && it.heldAt == null }
    }

    private fun defer(row: StorySubmission, code: String) {
        val now = Instant.now()
        row.dispatchedAt = null
        row.updatedAt = now
        val delay = retries.delays.getOrNull(row.retryCount)
        if (delay != null) {
            row.nextAttemptAt = now.plus(delay)
            row.retryCount++
        } else {
            hold(row, code, now)
        }
    }

    private fun hold(row: StorySubmission, code: String, now: Instant = Instant.now()) {
        row.dispatchedAt = null
        row.updatedAt = now
        row.nextAttemptAt = null
        row.heldAt = now
        row.holdReason = code
        events.publishEvent(SubmissionHeld(
            row.publicId, row.kind, code, row.retryCount + 1,
            OpsRequestContext(row.requestPlatform, row.requestCountry, row.requestLanguage, row.requestAppVersion),
        ))
    }

    private fun decide(row: StorySubmission, status: SubmissionStatus, issues: List<ModerationIssue>, code: String?, imageErrors: List<SubmissionImageError> = emptyList()) {
        // 일괄 검수 행은 실패로 끝내지 않고 실패 코드를 보류 원인으로 보류해 공개를 유지한다(MODERATION 4-1-15, 결정 20).
        if (status == SubmissionStatus.FAILED && row.backfill) {
            hold(row, requireNotNull(code) { "Failed submission requires an error code" })
            return
        }
        row.status = status
        row.issues = issues
        row.imageErrors = imageErrors
        row.errorCode = code
        row.decidedAt = Instant.now()
        row.updatedAt = row.decidedAt!!
        val story = row.storyId?.let { stories.findById(it).orElseThrow() }
        if (row.kind == SubmissionKind.PUBLISH) {
            publishReviews.decided(row, requireNotNull(story), status)?.let(events::publishEvent)
            return
        }
        if (story != null && status != SubmissionStatus.APPROVED) publishReviews.updateDeclined(story)
        val event = StoryModerationCompleted(row.memberId, row.publicId.toString(), story?.publicId?.toString(), status, row.attempt, mapper.readTree(row.inputForm).path("title").asText())
        events.publishEvent(event)
    }
}
