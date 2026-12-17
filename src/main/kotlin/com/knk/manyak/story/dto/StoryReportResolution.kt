package com.knk.manyak.story.dto

/** 신고 처리 결과(MODERATION 3-2-8). 값을 바꾸면 `chk_story_reports_resolution`도 함께 바꾼다. */
enum class StoryReportResolution {
    /** 공개 중단. */
    TAKEN_DOWN,
    /** 문제 없음. */
    NO_VIOLATION,
    /** 작성자가 이미 삭제한 스토리라 종결. 관리자가 스토리를 삭제하는 경로는 없다. */
    STORY_DELETED,
}
