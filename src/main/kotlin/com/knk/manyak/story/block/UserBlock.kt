package com.knk.manyak.story.block

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * 작성자 차단(MODERATION 3-2-4, KNK-2476). 회원 한 명이 작성자 한 명을 차단한 관계 한 행이다.
 * `(blocker_user_id, blocked_user_id)` UNIQUE가 쌍당 한 행을 보장하고, 작성자의 회원 식별자 대신 [publicId]만 외부에 나간다.
 */
@Entity
@Table(
    name = "user_blocks",
    uniqueConstraints = [
        UniqueConstraint(name = "uq_user_blocks_pair", columnNames = ["blocker_user_id", "blocked_user_id"]),
        UniqueConstraint(name = "uq_user_blocks_public_id", columnNames = ["public_id"]),
    ],
)
class UserBlock(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,

    @Column(name = "public_id", nullable = false, updatable = false)
    val publicId: UUID = UUID.randomUUID(),

    @Column(name = "blocker_user_id", nullable = false, updatable = false)
    val blockerUserId: Long,

    @Column(name = "blocked_user_id", nullable = false, updatable = false)
    val blockedUserId: Long,

    /** 차단을 요청한 기준 스토리. 같은 작성자를 다른 스토리로 다시 차단해도 바꾸지 않고, 스토리가 물리 삭제되면 DB가 NULL로 둔다. */
    @Column(name = "story_id", updatable = false)
    val storyId: Long?,

    /** 차단 시각. 목록 커서가 epoch 나노초로 싣고 PostgreSQL은 마이크로초까지 저장하므로 저장 전에 마이크로초로 자른다. */
    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS),
)

interface UserBlockRepository : JpaRepository<UserBlock, Long> {

    @Query("SELECT b FROM UserBlock b WHERE b.blockerUserId = :blocker AND b.blockedUserId = :blocked")
    fun findPair(@Param("blocker") blocker: Long, @Param("blocked") blocked: Long): UserBlock?

    @Query("SELECT b FROM UserBlock b WHERE b.blockerUserId = :blocker AND b.publicId = :publicId")
    fun findOwned(@Param("blocker") blocker: Long, @Param("publicId") publicId: UUID): UserBlock?

    /** 첫 페이지. 차단 시각 내림차순, 같으면 공개 식별자 내림차순. */
    @Query("SELECT b FROM UserBlock b WHERE b.blockerUserId = :blocker ORDER BY b.createdAt DESC, b.publicId DESC")
    fun firstPage(@Param("blocker") blocker: Long, page: Pageable): List<UserBlock>

    /** 커서 뒤 페이지. 커서 항목보다 엄격히 뒤의 행만 읽어 페이지 사이에 해제가 있어도 빠짐이나 중복이 없다. */
    @Query(
        "SELECT b FROM UserBlock b WHERE b.blockerUserId = :blocker " +
            "AND (b.createdAt < :at OR (b.createdAt = :at AND b.publicId < :publicId)) " +
            "ORDER BY b.createdAt DESC, b.publicId DESC",
    )
    fun pageAfter(
        @Param("blocker") blocker: Long,
        @Param("at") at: Instant,
        @Param("publicId") publicId: UUID,
        page: Pageable,
    ): List<UserBlock>

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM UserBlock b WHERE b.id = :id")
    fun deleteRow(@Param("id") id: Long): Int

    /** 회원이 한 차단과 받은 차단 전부. 탈퇴 트랜잭션에서 부른다. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM UserBlock b WHERE b.blockerUserId = :userId OR b.blockedUserId = :userId")
    fun deleteAllOf(@Param("userId") userId: Long): Int
}
