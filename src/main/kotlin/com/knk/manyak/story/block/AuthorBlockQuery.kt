package com.knk.manyak.story.block

import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.Repository
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Service

/**
 * 조회 경로가 쓰는 차단 판정(MODERATION 4-2-15 차단 여부 조회, STORY 4-1-1 차단 적용, KNK-2477).
 * 목록, 탐색, 홈 필터 섹션, 대체 검색은 쿼리의 NOT EXISTS([com.knk.manyak.story.repository.StoryListExpressions.NOT_BLOCKED])로 빼고,
 * 상세와 채팅 시작, 홈 수동 지정 섹션, 검색 재검사는 이 서비스로 판정한다. 캐시 없이 요청마다 읽어 차단과 해제 커밋 뒤 다음 요청부터 반영된다.
 */
@Service
class AuthorBlockQuery(private val blocks: UserBlockLookupRepository) {

    /** 요청 회원이 작성자를 차단했으면 참. 요청 회원이나 작성자가 없거나 같은 회원이면 거짓이다. */
    fun isBlocked(requesterId: Long?, authorId: Long?): Boolean =
        requesterId != null && authorId != null && requesterId != authorId && blocks.existsPair(requesterId, authorId)

    /** [authorIds] 가운데 요청 회원이 차단한 작성자. 요청 회원이 없거나 후보가 없으면 빈 집합이다. */
    fun blockedAmong(requesterId: Long?, authorIds: Collection<Long>): Set<Long> {
        if (requesterId == null || authorIds.isEmpty()) return emptySet()
        return blocks.findBlockedAmong(requesterId, authorIds.toSet()).toSet()
    }
}

/** [UserBlock]의 읽기 전용 조회. 쌍 유니크 인덱스(blocker_user_id, blocked_user_id)를 탄다. */
interface UserBlockLookupRepository : Repository<UserBlock, Long> {
    @Query("SELECT COUNT(b) > 0 FROM UserBlock b WHERE b.blockerUserId = :blocker AND b.blockedUserId = :blocked")
    fun existsPair(@Param("blocker") blocker: Long, @Param("blocked") blocked: Long): Boolean

    @Query("SELECT b.blockedUserId FROM UserBlock b WHERE b.blockerUserId = :blocker AND b.blockedUserId IN :authors")
    fun findBlockedAmong(@Param("blocker") blocker: Long, @Param("authors") authors: Collection<Long>): List<Long>
}
