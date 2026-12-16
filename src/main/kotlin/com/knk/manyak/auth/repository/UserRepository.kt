package com.knk.manyak.auth.repository

import com.knk.manyak.auth.entity.User
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** [UserRepository.findPublicIdsByIdIn], [UserRepository.findPublicIdsOfUndeleted]의 행. */
interface UserPublicIdRow {
    val id: Long
    val publicId: UUID
}

interface UserRepository : JpaRepository<User, Long> {
    // API 외부 식별자(public_id) 기준 조회. 순차 PK 열거(IDOR) 차단.
    fun findByPublicId(publicId: UUID): User?

    /** 내부 id 묶음의 공개 식별자. 엔티티를 영속성 컨텍스트에 올리지 않는다. 없는 id는 결과에 없다. */
    @Query("SELECT u.id AS id, u.publicId AS publicId FROM User u WHERE u.id IN :ids")
    fun findPublicIdsByIdIn(@Param("ids") ids: Collection<Long>): List<UserPublicIdRow>

    /** 탈퇴하지 않은 회원 전체의 공개 식별자. 엔티티를 영속성 컨텍스트에 올리지 않는다. Google Play 계정 식별값 조회가 훑는다. */
    @Query("SELECT u.id AS id, u.publicId AS publicId FROM User u WHERE u.status <> com.knk.manyak.auth.dto.UserStatus.DELETED")
    fun findPublicIdsOfUndeleted(): List<UserPublicIdRow>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.publicId = :publicId")
    fun findByPublicIdForUpdate(@Param("publicId") publicId: UUID): User?

    // 초대 코드로 초대자를 역해석한다(POST /auth/login/google의 inviteCode → 초대자 User). 없으면 null(무시).
    fun findByInviteCode(inviteCode: String): User?

    // 초대 코드 지연 발급 시 후보의 유일성을 확인한다(유니크 제약이 최종 방어, 이건 재시도용 사전 점검).
    fun existsByInviteCode(inviteCode: String): Boolean

    /**
     * 사용자 행을 비관적 쓰기 락으로 조회한다. 초대 코드 지연 발급에서 같은 사용자의 동시 GET /invite가
     * 서로 다른 코드로 덮어쓰지 않도록 발급을 직렬화한다(먼저 잡은 쪽이 발급하면 뒤는 그 값을 읽는다).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.id = :id")
    fun findByIdForUpdate(@Param("id") id: Long): User?

    /** 공유 잠금(PostgreSQL `FOR SHARE`). 탈퇴, 정지의 갱신과 충돌하고 다른 공유 잠금과는 양립한다. */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT u FROM User u WHERE u.id = :id")
    fun findByIdForShare(@Param("id") id: Long): User?

    /**
     * 정규화 키(KNK-1147)로 닉네임이 이미 쓰이는지 본다. **V82 부분 유니크 인덱스와 같은 식과 미삭제 조건**을 써야 사전 조회와
     * 저장 결과가 어긋나지 않는다(`replace(lower(nickname), ' ', '')` — [com.knk.manyak.auth.service.nicknameKeyOf]).
     * 공백은 KNK-1274부터 입력 단계에서 거부, 식은 호환 유지.
     * 가입 발급이 쓰는 형태로, 제외할 자기 자신이 없다.
     */
    @Query(
        value = "SELECT EXISTS (SELECT 1 FROM users u WHERE replace(lower(u.nickname), ' ', '') = :nicknameKey AND u.deleted_at IS NULL)",
        nativeQuery = true,
    )
    fun existsByNicknameKey(@Param("nicknameKey") nicknameKey: String): Boolean

    /** 위와 같되 **자기 자신은 제외**한다(대소문자만 바꾸는 변경을 막지 않기 위해). */
    @Query(
        value = """
        SELECT EXISTS (
            SELECT 1 FROM users u
            WHERE replace(lower(u.nickname), ' ', '') = :nicknameKey AND u.id <> :selfId AND u.deleted_at IS NULL
        )
        """,
        nativeQuery = true,
    )
    fun existsByNicknameKeyExcludingSelf(
        @Param("nicknameKey") nicknameKey: String,
        @Param("selfId") selfId: Long,
    ): Boolean

    /**
     * [id] 회원의 **보상 신원**(`coalesce(reward_identity_user_id, id)`)을 돌려준다(KNK-1053).
     * 1회성 보상의 멱등 키를 user_id가 아니라 이 값으로 만들어야, 재가입이 user_id를 갈아치워도 키가 리셋되지 않는다.
     * 회원이 없으면 null(호출부가 원래 id로 폴백한다).
     */
    @Query("SELECT coalesce(u.rewardIdentityUserId, u.id) FROM User u WHERE u.id = :id")
    fun findRewardIdentityUserId(@Param("id") id: Long): Long?

    /**
     * 회원 체험 스냅샷 완료를 기록한다(스펙 §4-3-7 B13, KNK-504). 아직 미스냅샷(NULL)인 계정만 채워, 동시 첫
     * 로그인 경합·재시도에도 최초 1회만 유효하게 남는다(이미 채워진 값은 덮지 않는다). 갱신 행 수를 반환한다.
     */
    @Transactional
    @Modifying
    @Query("UPDATE User u SET u.memberTrialSeededAt = :seededAt WHERE u.id = :id AND u.memberTrialSeededAt IS NULL")
    fun markMemberTrialSeeded(@Param("id") id: Long, @Param("seededAt") seededAt: Instant): Int
}
