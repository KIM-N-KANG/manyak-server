package com.knk.manyak.story.home

import com.knk.manyak.story.service.StoryListSort
import com.knk.manyak.story.repository.StoryListExpressions.LIKE_COUNT
import com.knk.manyak.story.repository.StoryListExpressions.NOT_BLOCKED
import com.knk.manyak.story.repository.StoryListExpressions.POPULAR_SCORE
import com.knk.manyak.story.repository.StoryListExpressions.TURN_COUNT
import com.knk.manyak.story.dto.StoryStatus
import com.knk.manyak.story.dto.StoryVisibility
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Repository

/** 공개 목록과 같은 집계, 인기 가중치와 public_id 동률 순서를 사용한다. 섹션당 한 번 선정한다. */
@Repository
class HomeStorySelector(private val entityManager: EntityManager) {
    /** [viewerId]가 차단한 작성자의 스토리는 쿼리에서 빼 상한을 그 밖의 스토리로 채운다(STORY 4-1-31, KNK-2477). */
    fun select(sort: StoryListSort, genres: Collection<String>, originalOnly: Boolean, officialId: Long?, limit: Int, viewerId: Long? = null): List<Long> {
        if (originalOnly && officialId == null) return emptyList()
        val order = when (sort) {
            StoryListSort.POPULAR -> POPULAR_SCORE
            StoryListSort.LATEST -> "s.createdAt"
            StoryListSort.LIKES -> LIKE_COUNT
            StoryListSort.CHATS -> TURN_COUNT
        }
        val params = mutableMapOf<String, Any>("status" to StoryStatus.PUBLISHED, "visibility" to StoryVisibility.PUBLIC)
        val where = StringBuilder("s.status = :status AND s.visibility = :visibility AND s.deletedAt IS NULL")
        if (viewerId != null) { where.append(" AND $NOT_BLOCKED"); params["viewerId"] = viewerId }
        // 공개 검수 표시가 있는 스토리는 공개 여부가 거짓이다. 설정이 꺼져 있으면 표시를 보지 않는다(STORY 3-1-7).
        if (com.knk.manyak.story.dto.PublishReviewGate.enforced) where.append(" AND s.publishReviewStatus IS NULL")
        if (originalOnly) { where.append(" AND s.userId = :owner"); params["owner"] = officialId!! }
        if (genres.isNotEmpty()) {
            val conditions = genres.mapIndexed { index, genre ->
                val escaped = genre.lowercase().replace(" ", "").replace("!", "!!").replace("%", "!%").replace("_", "!_")
                params["genre$index"] = "%,$escaped,%"
                "CONCAT(',', REPLACE(LOWER(COALESCE(s.genre, '')), ' ', ''), ',') LIKE :genre$index ESCAPE '!'"
            }
            where.append(" AND (").append(conditions.joinToString(" OR ")).append(')')
        }
        val query = entityManager.createQuery("SELECT s.id FROM Story s WHERE $where ORDER BY $order DESC, s.publicId DESC", Long::class.javaObjectType)
        params.forEach { (name, value) -> query.setParameter(name, value) }
        return query.setMaxResults(limit).resultList
    }
}
