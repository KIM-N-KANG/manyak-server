package com.knk.manyak.story.repository

import com.knk.manyak.story.entity.StoryReport
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.Instant

interface StoryReportRepository : JpaRepository<StoryReport, Long> {
    /** 스토리의 미처리 신고를 id 순으로 잠근다. 호출자는 스토리 행을 먼저 잠근다(MODERATION 5-2-1). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM StoryReport r WHERE r.storyId = :storyId AND r.resolvedAt IS NULL ORDER BY r.id")
    fun lockOpenForStory(@Param("storyId") storyId: Long): List<StoryReport>

    /** [lockOpenForStory]와 같으나 접수 시각이 [until] 이하인 행만 잠근다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(
        "SELECT r FROM StoryReport r WHERE r.storyId = :storyId AND r.resolvedAt IS NULL AND r.createdAt <= :until ORDER BY r.id",
    )
    fun lockOpenForStoryUntil(@Param("storyId") storyId: Long, @Param("until") until: Instant): List<StoryReport>

    @Query("SELECT COUNT(r) FROM StoryReport r WHERE r.storyId = :storyId AND r.resolvedAt IS NULL")
    fun countOpenForStory(@Param("storyId") storyId: Long): Long
}
