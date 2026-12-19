package com.knk.manyak.chat.repository

import com.knk.manyak.chat.entity.StoryChatShare
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.util.UUID

interface StoryChatShareRepository : JpaRepository<StoryChatShare, Long> {

    /** 멱등 재발급 판정(스펙 §4-3-11): 같은 채팅·커트라인 조합의 공유가 이미 있으면 그것을 그대로 쓴다. */
    fun findByChatIdAndTurnCutoff(chatId: Long, turnCutoff: Int): StoryChatShare?

    /** 공유 열람 토큰으로 조회한다. 없으면 null이고 호출부가 404로 통일한다(존재 여부 비노출). */
    fun findByPublicId(publicId: UUID): StoryChatShare?

    /** 검수 결과 반영 전 공유 행을 잠근다(KNK-2500). 반영은 이 잠금 뒤 회차를 확인한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from StoryChatShare s where s.id = :id")
    fun lockById(@Param("id") id: Long): StoryChatShare?

    /**
     * [turnNumber]번째 턴이 바뀐 채팅의 공유 가운데 그 턴을 범위에 포함하는 행을 다시 검수 대기로 되돌린다(KNK-2500, CHAT BACKEND 4-1-9).
     * 재생성과 입력 수정 저장이 채팅 행 잠금 안에서 부른다(잠금 순서 채팅 다음 공유). 회차를 올려 진행 중인 검수의 늦은 결과를 버린다.
     */
    @Modifying(flushAutomatically = true)
    @Query(
        value = """
            UPDATE story_chat_shares
            SET review_status = 'PENDING', review_attempt = review_attempt + 1, review_retry_count = 0,
                review_next_attempt_at = NULL, review_dispatched_at = NULL, review_held_at = NULL,
                review_error_code = NULL, reviewed_hash = NULL, reviewed_at = NULL
            WHERE chat_id = :chatId AND turn_cutoff >= :turnNumber
        """,
        nativeQuery = true,
    )
    fun reopenReviewFrom(@Param("chatId") chatId: Long, @Param("turnNumber") turnNumber: Int): Int
}
