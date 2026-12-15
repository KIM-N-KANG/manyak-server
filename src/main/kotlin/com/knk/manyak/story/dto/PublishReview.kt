package com.knk.manyak.story.dto

/** 간편 제작 공개 검수 표시(MODERATION 3-1-7). 값과 전이는 MODERATION 4-1-14가 정한다. */
enum class PublishReviewStatus { PENDING, REQUIRED, REJECTED }

/**
 * 공개 검수 설정(`MANYAK_MODERATION_PUBLISH_REVIEW_ENABLED`, 기본 켬)의 현재 값.
 * 엔티티의 공개 판정이 주입 없이 읽어야 해서 기동 때 [com.knk.manyak.story.submission.PublishReviewSettings]가 값을 넣는다.
 * 끄면 공개 판정이 공개 검수 표시를 무시하고 새 공개 검수를 접수하지 않는다.
 */
object PublishReviewGate {
    @Volatile var enforced: Boolean = true
}
