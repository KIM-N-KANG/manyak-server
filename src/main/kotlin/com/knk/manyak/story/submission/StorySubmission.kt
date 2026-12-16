package com.knk.manyak.story.submission

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.domain.Pageable
import java.time.Instant
import java.util.UUID

/** `PUBLISH`는 간편 제작 완성본의 공개 검수다(MODERATION 4-1-14). 회원 API에는 나타나지 않는다. */
enum class SubmissionKind { CREATE, UPDATE, PUBLISH }
enum class SubmissionStatus { PENDING, APPROVED, REJECTED, FAILED }
@JsonIgnoreProperties(ignoreUnknown = true)
data class ModerationIssue(val path: String = "", val type: String = "", val rule: String = "", val reason: String = "")

data class SubmissionImageError(val path: String = "", val errorCode: String = "")

@Entity
@Table(name = "story_submissions")
class StorySubmission(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long = 0,
    @Column(name = "public_id", nullable = false, unique = true) val publicId: UUID = UUID.randomUUID(),
    // 공개 검수(PUBLISH)는 게스트 소유 스토리와 탈퇴 정리 뒤에 NULL이다. 다른 종류는 항상 있다(ck_story_submissions_owner).
    @Column(name = "user_id") val userId: Long?,
    @Column(name = "story_id") var storyId: Long? = null,
    @Enumerated(EnumType.STRING) @Column(nullable = false) val kind: SubmissionKind,
    @JdbcTypeCode(SqlTypes.JSON) @Column(nullable = false, columnDefinition = "jsonb") var payload: String,
    @JdbcTypeCode(SqlTypes.JSON) @Column(name = "input_form", nullable = false, columnDefinition = "jsonb") var inputForm: String = "{}",
    @JdbcTypeCode(SqlTypes.JSON) @Column(name = "image_copies", nullable = false, columnDefinition = "jsonb") var imageCopies: Map<String, String> = emptyMap(),
    @Enumerated(EnumType.STRING) @Column(nullable = false) var status: SubmissionStatus = SubmissionStatus.PENDING,
    @JdbcTypeCode(SqlTypes.JSON) @Column(nullable = false, columnDefinition = "jsonb") var issues: List<ModerationIssue> = emptyList(),
    @JdbcTypeCode(SqlTypes.JSON) @Column(name = "image_errors", nullable = false, columnDefinition = "jsonb") var imageErrors: List<SubmissionImageError> = emptyList(),
    @Column(name = "error_code") var errorCode: String? = null,
    @Column(nullable = false) var attempt: Int = 1,
    @Column(name = "retry_count", nullable = false) var retryCount: Int = 0,
    @Column(name = "next_attempt_at") var nextAttemptAt: Instant? = null,
    @Column(name = "held_at") var heldAt: Instant? = null,
    @Column(name = "hold_reason") var holdReason: String? = null,
    @Column(name = "dispatched_at") var dispatchedAt: Instant? = null,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = Instant.now(),
    @Column(name = "decided_at") var decidedAt: Instant? = null,
    // 마지막 접수 요청의 플랫폼, 국가 코드, 언어 코드, 버전(MODERATION 3-2). 보류 Slack 알림 3줄에 쓴다. IP 주소는 저장하지 않는다.
    @Column(name = "request_platform", length = 16) var requestPlatform: String? = null,
    @Column(name = "request_country", length = 2) var requestCountry: String? = null,
    @Column(name = "request_language", length = 8) var requestLanguage: String? = null,
    @Column(name = "request_app_version", length = 50) var requestAppVersion: String? = null,
    // 공개 검수 접수 때의 검수 대상 내용 해시(v1 SHA-256). 내용이 같은 반려 재사용 판정(결정 19).
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "content_hash", length = 64, columnDefinition = "char(64)") var contentHash: String? = null,
    // 일괄 검수 채우기 작업이 넣은 행(KNK-2479). 선점은 거짓인 행을 먼저 고른다.
    @Column(nullable = false) val backfill: Boolean = false,
) {
    /** 회원 API가 다루는 행의 소유 회원. 공개 검수 행은 회원 API에 오지 않으므로 항상 있다. */
    val memberId: Long get() = requireNotNull(userId) { "Member submission requires an owner" }

    fun resubmit(payload: String, now: Instant = Instant.now()) {
        this.payload = payload
        imageCopies = emptyMap()
        status = SubmissionStatus.PENDING
        issues = emptyList()
        imageErrors = emptyList()
        errorCode = null
        decidedAt = null
        retryCount = 0
        nextAttemptAt = null
        heldAt = null
        holdReason = null
        attempt++
        dispatchedAt = null
        updatedAt = now
    }
}

interface StorySubmissionRepository : JpaRepository<StorySubmission, Long> {
    fun findByPublicId(publicId: UUID): StorySubmission?
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from StorySubmission s where s.id = :id")
    fun lockById(id: Long): StorySubmission?
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from StorySubmission s where s.storyId = :storyId and s.status = com.knk.manyak.story.submission.SubmissionStatus.PENDING")
    fun lockPendingForStory(storyId: Long): List<StorySubmission>
    fun existsByStoryIdAndStatus(storyId: Long, status: SubmissionStatus): Boolean
    fun findFirstByStoryIdAndStatusNotAndKindNotOrderByCreatedAtDescIdDesc(storyId: Long, status: SubmissionStatus, kind: SubmissionKind): StorySubmission?
    /** 승인되지 않은 행은 스토리당 하나라 결과가 하나다(`uq_story_submissions_unapproved`). 승인된 공개 검수 행은 감사용으로 남아 여럿일 수 있다. */
    fun findFirstByStoryIdAndKindAndStatusNot(storyId: Long, kind: SubmissionKind, status: SubmissionStatus): StorySubmission?
    fun findByUserIdAndStatusNotAndKindNotOrderByCreatedAtDescIdDesc(userId: Long, status: SubmissionStatus, kind: SubmissionKind, pageable: Pageable): List<StorySubmission>
    @Modifying @Query("delete from StorySubmission s where s.storyId = :storyId")
    fun deleteForStory(storyId: Long)
    /** 탈퇴 정리. 공개 검수 행은 지우지 않고 회원만 비워 탈퇴 뒤에도 공개로 남는 스토리의 검수를 이어간다(MODERATION 4-1-14). */
    @Modifying @Query("delete from StorySubmission s where s.userId = :userId and s.kind <> com.knk.manyak.story.submission.SubmissionKind.PUBLISH")
    fun deleteForUser(userId: Long)
    @Modifying @Query(value = "UPDATE story_submissions SET user_id = NULL WHERE user_id = :userId AND kind = 'PUBLISH'", nativeQuery = true)
    fun detachPublishReviewsOf(userId: Long)
}

data class SubmissionAccepted(val submissionId: String, val status: SubmissionStatus = SubmissionStatus.PENDING)
data class SubmissionMetadata(val submissionId: String, val status: SubmissionStatus, val issues: List<ModerationIssue>, val errorCode: String?, val imageErrors: List<SubmissionImageError>)
/** 선점 1회. [kind]와 [backfill]은 실행 스팬의 태그로만 쓴다(MODERATION 5-4-5). */
data class SubmissionRequested(val id: Long, val attempt: Int, val kind: SubmissionKind? = null, val backfill: Boolean = false)
data class StoryModerationCompleted(val userId: Long, val submissionId: String, val storyId: String?, val status: SubmissionStatus, val attempt: Int, val title: String)
