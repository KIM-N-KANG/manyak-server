package com.knk.manyak.story.report

import com.knk.manyak.global.observability.slack.OpsRequestContext
import com.knk.manyak.story.dto.StoryReportReason
import java.time.Instant

/** 신고 접수 알림용 이벤트(KNK-1020). 알림에 필요한 표시 정보만 담는다(엔티티 비전달). */
data class StoryReportedEvent(
    val reportId: Long,
    val storyPublicId: String,
    val storyTitle: String,
    val reason: StoryReportReason,
    val detail: String?,
    val createdAt: Instant,
    /** 신고한 회원의 내부 id. Slack 알림에 닉네임을 붙인다. */
    val reporterUserId: Long,
    /** Slack 알림 3줄의 요청 값(platform 2-2). 비동기 리스너는 요청을 읽지 못해 이벤트에 담는다. */
    val request: OpsRequestContext = OpsRequestContext.NONE,
)
