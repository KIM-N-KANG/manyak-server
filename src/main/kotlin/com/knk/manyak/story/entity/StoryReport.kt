package com.knk.manyak.story.entity

import com.knk.manyak.story.dto.StoryReportReason
import com.knk.manyak.story.dto.StoryReportResolution
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.time.Instant

/**
 * 스토리 신고(스펙 §4-3-1 스토리 신고, KNK-1020).
 *
 * `(user_id, story_id)` UNIQUE로 같은 회원의 같은 스토리 중복 신고를 DB가 멱등 흡수한다(좋아요와 동일 관례).
 * 접수 원장이자 운영 Slack 알림의 앵커다. 처리 상태 세 컬럼은 MODERATION이 기록한다(MODERATION 3-2-8, KNK-2503).
 */
@Entity
@Table(
    name = "story_reports",
    uniqueConstraints = [
        UniqueConstraint(
            name = "uq_story_reports_user_story",
            columnNames = ["user_id", "story_id"],
        ),
    ],
)
class StoryReport(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,

    // 신고한 회원(users.id). 게스트는 신고할 수 없어 nullable이 아니다.
    @Column(name = "user_id", nullable = false)
    val userId: Long,

    @Column(name = "story_id", nullable = false)
    val storyId: Long,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    val reason: StoryReportReason,

    // 자유 서술(선택, 상한 500자 — 요청 검증). ETC 사유의 맥락 전달이 주 용도다.
    @Column(columnDefinition = "TEXT")
    val detail: String? = null,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant = Instant.now(),

    // 처리 시각, 결과, 처리한 관리자. 셋 다 NULL이면 미처리이고 함께 채운다(chk_story_reports_resolution).
    @Column(name = "resolved_at")
    var resolvedAt: Instant? = null,

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    var resolution: StoryReportResolution? = null,

    @Column(name = "resolved_by_user_id")
    var resolvedByUserId: Long? = null,
) {
    fun resolve(result: StoryReportResolution, adminUserId: Long, at: Instant) {
        check(resolvedAt == null) { "이미 처리된 신고입니다." }
        resolvedAt = at
        resolution = result
        resolvedByUserId = adminUserId
    }
}
