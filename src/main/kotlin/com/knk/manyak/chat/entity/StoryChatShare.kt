package com.knk.manyak.chat.entity

import com.knk.manyak.chat.dto.ChatShareReviewRule
import com.knk.manyak.chat.dto.ChatShareReviewStatus
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.util.UUID

/**
 * 채팅 공유 링크(스펙 §4-3-11, KNK-706). 발급 시점까지의 채팅을 읽기 전용으로 여는 토큰이다.
 *
 * 메시지를 복사하지 않고 발급 시점의 `story_chats.current_turn`만 [turnCutoff]로 기록해 시점을 고정한다
 * — 이후 원본이 진행돼도 열람 내용은 변하지 않고, 커트라인 이내 턴의 재생성 결과(활성본)는 반영된다.
 * 삭제 컬럼이 없어 유효성은 원본 채팅의 `deleted_at`에 종속된다(공유 해지 기능 없음).
 *
 * 공유는 AI 대화 검수를 통과해야 열린다(KNK-2500, CHAT BACKEND 4-1-9, 결정 31). 검수 큐 컬럼(`review_*`)은
 * `ChatShareReviewStore`가 JDBC로 선점하고 `ChatShareReviewTransactions`가 행 잠금 뒤 회차를 확인해 반영한다.
 */
@Entity
@Table(
    name = "story_chat_shares",
    uniqueConstraints = [
        UniqueConstraint(
            name = "uq_story_chat_shares_chat_cutoff",
            columnNames = ["chat_id", "turn_cutoff"],
        ),
    ],
)
class StoryChatShare(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,

    // 공유 열람 토큰. 추측 불가 UUID 보유가 곧 접근 수단이므로 채팅 public_id와 무관한 별도 값을 발급한다.
    @Column(name = "public_id", nullable = false, unique = true, updatable = false)
    val publicId: UUID = UUID.randomUUID(),

    @Column(name = "chat_id", nullable = false)
    val chatId: Long,

    // 발급 시점의 진행 턴 수. 열람은 이 값 이하의 턴만 구성한다.
    @Column(name = "turn_cutoff", nullable = false)
    val turnCutoff: Int,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant = Instant.now(),

    @Enumerated(EnumType.STRING)
    @Column(name = "review_status", nullable = false, length = 16)
    var reviewStatus: ChatShareReviewStatus = ChatShareReviewStatus.PENDING,

    // 승인 때 검수한 공유 턴 내용의 SHA-256. 열람은 지금 턴의 해시가 이 값과 같을 때만 연다.
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "reviewed_hash", length = 64, columnDefinition = "char(64)")
    var reviewedHash: String? = null,

    @Column(name = "review_attempt", nullable = false)
    var reviewAttempt: Int = 0,

    @Column(name = "review_retry_count", nullable = false)
    var reviewRetryCount: Int = 0,

    @Column(name = "review_next_attempt_at")
    var reviewNextAttemptAt: Instant? = null,

    @Column(name = "review_dispatched_at")
    var reviewDispatchedAt: Instant? = null,

    @Column(name = "review_held_at")
    var reviewHeldAt: Instant? = null,

    @Column(name = "review_error_code", length = 40)
    var reviewErrorCode: String? = null,

    // 반려 규칙 코드와 경로만. AI 사유 문장은 사용자 글을 인용할 수 있어 저장하지 않는다.
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "review_rules", nullable = false, columnDefinition = "jsonb")
    var reviewRules: List<ChatShareReviewRule> = emptyList(),

    @Column(name = "reviewed_at")
    var reviewedAt: Instant? = null,
)
