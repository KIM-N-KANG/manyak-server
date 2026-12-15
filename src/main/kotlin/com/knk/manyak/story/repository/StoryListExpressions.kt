package com.knk.manyak.story.repository

import com.knk.manyak.story.service.StoryListSort.Companion.POPULAR_LIKE_WEIGHT

/** 공개 목록과 홈 선정이 공유하는 JPQL 집계식. 스토리 별칭은 s, 채팅 별칭은 c다. */
object StoryListExpressions {
    // 삭제된 채팅과 입력 수정으로 숨긴 턴, 재생성 횟수를 모두 포함하고 포크로 복사한 턴은 제외한다.
    const val TURN_COUNT = "(SELECT COALESCE(SUM(c.currentTurn + c.hiddenTurnCount + c.regeneratedCount - c.forkedFromTurn), 0) FROM StoryChat c WHERE c.storyId = s.id)"
    // COUNT(*)라야 PostgreSQL이 좋아요 행의 id를 읽으러 힙에 가지 않고 idx_story_likes_story만으로 센다.
    const val LIKE_COUNT = "(SELECT COUNT(*) FROM StoryLike l WHERE l.storyId = s.id)"
    // 요청 회원(:viewerId)이 차단한 작성자의 스토리를 뺀다(STORY 4-1-1, KNK-2477). :viewerId가 null이면 조건이 사라진다.
    // 게스트 스토리(s.userId NULL)는 비교가 참이 되지 않아 남고, 자기 자신은 체크 제약으로 차단 행이 없다.
    // PostgreSQL 실행 계획은 요청 회원의 차단 행을 한 번 읽어 해시로 만들고 스토리 행을 해시 안티 조인으로 거른다.
    // 스토리마다 차단 행을 다시 찾지 않는다.
    const val NOT_BLOCKED = "(:viewerId IS NULL OR NOT EXISTS (SELECT ub.id FROM UserBlock ub WHERE ub.blockerUserId = :viewerId AND ub.blockedUserId = s.userId))"
    const val POPULAR_SCORE = "($LIKE_COUNT * $POPULAR_LIKE_WEIGHT + $TURN_COUNT)"
}
