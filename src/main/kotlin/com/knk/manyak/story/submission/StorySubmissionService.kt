package com.knk.manyak.story.submission

import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.service.AccountLockService
import com.knk.manyak.story.dto.*
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.story.service.GenreInputValidator
import com.knk.manyak.story.service.StoryEditService
import com.knk.manyak.auth.security.SuspensionGuard
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.JsonNode
import java.util.UUID

@Service
class StorySubmissionService(
    private val submissions: StorySubmissionRepository,
    private val stories: StoryRepository,
    private val locks: AccountLockService,
    private val forms: SubmissionFormAssembler,
    private val edit: StoryEditService,
    private val mapper: ObjectMapper,
    private val suspension: SuspensionGuard,
    private val genres: GenreInputValidator,
    private val drafts: com.knk.manyak.story.draft.StoryDraftRepository,
    private val requestContexts: com.knk.manyak.global.observability.slack.OpsRequestContextResolver,
) {
    @Transactional
    fun create(request: CreateGeneralStoryRequest, userId: Long): SubmissionAccepted {
        requireMember(userId)
        val normalized = request.copy(protagonistName = com.knk.manyak.story.service.normalizeProtagonistName(request.protagonistName), genres = genres.normalize(request.genres))
        val form = forms.create(normalized, userId)
        val accepted = accept(submissions.save(StorySubmission(userId = userId, kind = SubmissionKind.CREATE,
            payload = mapper.writeValueAsString(normalized), inputForm = mapper.writeValueAsString(form))))
        request.draftId?.let { drafts.deleteOwned(it, userId) }
        return accepted
    }

    @Transactional
    fun update(storyId: String, request: UpdateStoryRequest, userId: Long): Any {
        requireMember(userId)
        val story = ownedStory(storyId, userId, true)
        requireNoPending(story.id)
        if (request.visibility != null && request.copy(visibility = null) == UpdateStoryRequest() &&
            !(story.takenDownAt != null && request.visibility == com.knk.manyak.story.dto.StoryVisibility.PUBLIC)) {
            edit.updateStory(storyId, userId, request)
            return editForm(storyId, userId)
        }
        val previous = submissions.findFirstByStoryIdAndStatusNotOrderByCreatedAtDescIdDesc(story.id, SubmissionStatus.APPROVED)
        val priorImageIds = previous?.let { mapper.readTree(it.inputForm).path("characters").toList()
            .flatMap { character -> character.path("images").toList() }
            .mapNotNull { image -> image.path("id").takeUnless { it.isNull || it.isMissingNode }?.asText() }.toSet() }.orEmpty()
        val normalized = request.copy(protagonistName = com.knk.manyak.story.service.normalizeProtagonistName(request.protagonistName), genres = request.genres?.let { genres.normalize(it, story.genre) })
        val form = forms.update(story, normalized, userId, allowDeletedImages = previous != null, previousImageIds = priorImageIds)
        // 장르는 제출 시 확정한다. 승인 경로는 이 payload를 다시 검증하지 않는다.
        val submission = previous?.let { submissions.lockById(it.id) } ?: StorySubmission(userId = userId,
            storyId = story.id, kind = SubmissionKind.UPDATE, payload = mapper.writeValueAsString(normalized))
        if (previous != null) submission.resubmit(mapper.writeValueAsString(normalized))
        submission.inputForm = mapper.writeValueAsString(form)
        return accept(submissions.save(submission))
    }

    @Transactional
    fun resubmit(id: String, request: CreateGeneralStoryRequest, userId: Long): SubmissionAccepted {
        requireMember(userId)
        val row = owned(id, userId)
        val submission = submissions.lockById(row.id) ?: missing()
        if (submission.kind != SubmissionKind.CREATE || submission.status !in setOf(SubmissionStatus.REJECTED, SubmissionStatus.FAILED)) conflict()
        val normalized = request.copy(protagonistName = com.knk.manyak.story.service.normalizeProtagonistName(request.protagonistName), genres = genres.normalize(request.genres))
        val form = forms.create(normalized, userId)
        submission.resubmit(mapper.writeValueAsString(normalized))
        submission.inputForm = mapper.writeValueAsString(form)
        request.draftId?.let { drafts.deleteOwned(it, userId) }
        return accept(submission)
    }

    @Transactional(readOnly = true)
    fun get(id: String, userId: Long): Map<String, Any?> = response(owned(id, userId))

    /** 항목은 상세와 같다. 스토리와 수정본의 현재 폼은 행마다가 아니라 한 번에 읽는다(KNK-2077). */
    @Transactional(readOnly = true)
    fun list(userId: Long, limit: Int): List<Map<String, Any?>> {
        val rows = submissions.findByUserIdAndStatusNotOrderByCreatedAtDescIdDesc(userId, SubmissionStatus.APPROVED, PageRequest.of(0, limit.coerceIn(1, 100)))
        val storyIds = rows.mapNotNull { it.storyId }.distinct()
        val storiesById = if (storyIds.isEmpty()) emptyMap() else stories.findAllById(storyIds).associateBy { it.id }
        // 승인본이 아닌 수정본은 현재 스토리에 요청을 적용해 복원한다(currentForm). 그 바탕 폼을 행 순서대로 판정하며 묶어 읽는다.
        val liveForms = edit.getEditForms(rows.filter { it.kind == SubmissionKind.UPDATE && it.status != SubmissionStatus.APPROVED }
            .mapNotNull { storiesById[it.storyId] }.distinct(), userId)
        return rows.map { response(it, it.storyId?.let(storiesById::get), it.storyId?.let(liveForms::get)) }
    }

    @Transactional(readOnly = true)
    fun editForm(storyId: String, userId: Long?): JsonNode {
        val live = edit.getEditForm(storyId, userId)
        val story = stories.findByPublicIdAndDeletedAtIsNull(uuid(storyId)) ?: missing()
        val row = submissions.findFirstByStoryIdAndStatusNotOrderByCreatedAtDescIdDesc(story.id, SubmissionStatus.APPROVED)
        val form = if (row == null) mapper.valueToTree<tools.jackson.databind.node.ObjectNode>(live) else currentForm(row)
        form.set("submission", mapper.valueToTree(row?.let {
            SubmissionMetadata(it.publicId.toString(), it.status, forms.remap(it.issues, mapper.readTree(it.inputForm), form), it.errorCode,
                forms.remapImageErrors(it.imageErrors, mapper.readTree(it.inputForm), form))
        }))
        return form
    }

    @Transactional
    fun delete(id: String, userId: Long) {
        requireMember(userId)
        val row = owned(id, userId)
        row.storyId?.let { stories.findById(it).orElse(null)?.let { story -> stories.findByPublicIdAndDeletedAtIsNullForUpdate(story.publicId) } }
        val locked = submissions.lockById(row.id) ?: missing()
        if (locked.status == SubmissionStatus.APPROVED) conflict()
        submissions.delete(locked)
    }

    fun requireNoPending(storyId: Long) {
        if (submissions.existsByStoryIdAndStatus(storyId, SubmissionStatus.PENDING)) conflict()
    }

    /** 생성, 수정, 재제출 접수가 모두 거친다. 접수 요청의 값을 남겨 비동기 보류 알림이 쓴다(MODERATION 5-4-7). */
    private fun accept(row: StorySubmission): SubmissionAccepted {
        val request = requestContexts.current()
        row.requestPlatform = request.platform
        row.requestCountry = request.country
        row.requestLanguage = request.language
        row.requestAppVersion = request.appVersion
        return SubmissionAccepted(row.publicId.toString())
    }

    private fun response(row: StorySubmission, story: Story? = null, liveForm: StoryEditFormResponse? = null): Map<String, Any?> {
        val form = restoredForm(row, story, liveForm)
        return linkedMapOf("submissionId" to row.publicId.toString(), "storyId" to row.storyId?.let { (story ?: stories.findById(it).orElse(null))?.publicId?.toString() },
            "kind" to row.kind, "payload" to form, "status" to row.status,
            "issues" to forms.remap(row.issues, mapper.readTree(row.inputForm), form), "errorCode" to row.errorCode,
            "imageErrors" to forms.remapImageErrors(row.imageErrors, mapper.readTree(row.inputForm), form),
            "createdAt" to row.createdAt, "updatedAt" to row.updatedAt, "decidedAt" to row.decidedAt)
    }

    /** 소유자 상세와 관리자 상세가 같은 복원 규칙을 사용한다. */
    internal fun restoredForm(row: StorySubmission, story: Story? = null, liveForm: StoryEditFormResponse? = null): tools.jackson.databind.node.ObjectNode {
        val form = if (row.status == SubmissionStatus.APPROVED) mapper.readTree(row.inputForm) as tools.jackson.databind.node.ObjectNode else currentForm(row, story, liveForm)
        form.remove("submission")
        return form
    }

    private fun currentForm(row: StorySubmission, story: Story? = null, liveForm: StoryEditFormResponse? = null): tools.jackson.databind.node.ObjectNode = when (row.kind) {
        SubmissionKind.CREATE -> forms.create(mapper.readValue(row.payload, CreateGeneralStoryRequest::class.java), row.userId, false)
        SubmissionKind.UPDATE -> forms.update(story ?: stories.findById(requireNotNull(row.storyId)).orElseThrow(),
            mapper.readValue(row.payload, UpdateStoryRequest::class.java), row.userId, false, true, liveForm = liveForm)
    }

    private fun requireMember(userId: Long) {
        val user = locks.lock(userId) ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        if (user.status == UserStatus.DELETED) throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        suspension.requireActive(userId)
    }
    private fun owned(id: String, userId: Long): StorySubmission = submissions.findByPublicId(uuid(id))?.takeIf { it.userId == userId } ?: missing()
    private fun ownedStory(id: String, userId: Long, lock: Boolean): Story {
        val story = (if (lock) stories.findByPublicIdAndDeletedAtIsNullForUpdate(uuid(id)) else stories.findByPublicIdAndDeletedAtIsNull(uuid(id))) ?: missing()
        if (story.userId != userId) throw ResponseStatusException(HttpStatus.FORBIDDEN, "스토리를 수정할 권한이 없습니다.")
        return story
    }
    private fun uuid(id: String): UUID = try { UUID.fromString(id) } catch (_: IllegalArgumentException) { missing() }
    private fun missing(): Nothing = throw ResponseStatusException(HttpStatus.NOT_FOUND, "제출본 또는 스토리를 찾을 수 없습니다.")
    private fun conflict(): Nothing = throw ResponseStatusException(HttpStatus.CONFLICT, "검수 상태에서 허용되지 않는 요청입니다.")
}
