package com.knk.manyak.auth.service

import com.knk.manyak.auth.alert.AccountWithdrawn
import com.knk.manyak.auth.dto.SocialProvider
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.event.AppleTokenRevocationRequested
import com.knk.manyak.auth.repository.SocialAccountRepository
import com.knk.manyak.auth.social.AppleTokenCipher
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.auth.token.RefreshTokenStore
import com.knk.manyak.global.observability.analytics.ServerAnalytics
import com.knk.manyak.global.observability.slack.OpsRequestContextResolver
import com.knk.manyak.auth.event.UserWithdrawnEvent
import org.springframework.context.ApplicationEventPublisher
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 회원 탈퇴(KNK-1019, 스펙 §4-3-5). 앱 심사 요건.
 *
 * - soft delete: `users` 행은 남기고 status만 DELETED로 전환한다(FK·집계·스토리 작성자 참조 보존).
 * - 개인정보 파기(2026-08-30 팀 결정): 닉네임 익명화 + 프로필 이미지 제거 + 소셜 연동 이메일 삭제.
 * - 소셜 연동은 **행을 지우지 않고 tombstone으로 남긴다**(KNK-1053). 하드 삭제하면 소셜 신원 ↔ 계정 링크가
 *   사라져 같은 소셜 계정의 재가입마다 완전히 새 `users` 행이 생기고, user_id에 매달린 1회성 혜택
 *   (가입 보상·초대 제출 자격)이 전부 리셋된다. 행을 남기면 `(provider, provider_user_id)` 유니크가
 *   재가입에게 그 행의 재사용을 강제한다. 재가입은 여전히 **새 계정**이다(계정 부활 아님 — 탈퇴한
 *   스토리·크레딧이 되살아나면 앱 심사에서 삭제 미이행으로 읽힌다).
 * - 탈퇴 직전 상태를 `withdrawn_from_status`에 남긴다(KNK-1053) — 재가입 계정의 정지 제재 승계 근거.
 * - 소유 스토리는 공개 상태를 유지한다(팀 결정). 작성자 표기는 익명화된 닉네임이 자연 반영된다.
 * - refresh는 전 family 폐기, 잔여 access 토큰은 해석 계층(CurrentUserIdArgumentResolver)이 전면 401로 무효화한다.
 * - 다른 모듈의 회원 데이터(제출본·초안·디바이스 푸시 토큰·알림 내역)는 [UserWithdrawnEvent]를 받은 각 모듈의 동기
 *   리스너가 같은 트랜잭션 안에서 하드 삭제한다(KNK-2063). 리스너가 실패하면 탈퇴 전체가 롤백된다.
 * - 운영 Slack 알림은 별도 이벤트 [AccountWithdrawn]으로 커밋 뒤 비동기로 보낸다(KNK-2450, ACCOUNT 5-4-7).
 */
@Service
class UserWithdrawalService(
    private val userRepository: UserRepository,
    private val socialAccountRepository: SocialAccountRepository,
    private val refreshTokenStore: RefreshTokenStore,
    private val analytics: ServerAnalytics,
    private val events: ApplicationEventPublisher,
    private val appleTokenCipher: AppleTokenCipher,
    private val requestContexts: OpsRequestContextResolver,
) {

    @Transactional
    fun withdraw(userId: Long?, appleAuthorizationCode: String? = null) {
        val id = userId ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "유효하지 않은 인증입니다.")
        // 알림의 요청 값. 커밋 뒤 비동기 리스너는 요청을 읽지 못하므로 요청 스레드에서 잡는다.
        val request = requestContexts.current()
        // 사용자 행을 **잠그고** 읽는다(KNK-1053, Codex 4차 리뷰 P1). [User]에는 `@Version`도 `@DynamicUpdate`도
        // 없어 dirty checking UPDATE가 전 컬럼을 자기 스냅샷으로 덮는다. 잠그지 않으면 탈퇴가 읽은 뒤 커밋된
        // 동시 갱신이 통째로 되돌아간다 — `inviter_user_id`(초대 제출 소진)가 NULL로 복구되면 그 tombstone으로
        // 재가입한 계정이 초대 보상을 다시 받는다. 되돌아갈 수 있는 건 그 컬럼만이 아니다: `rejoined_at`·
        // `reward_identity_user_id`·`member_trial_seeded_at`·`migration_attempts`·`invite_code`까지 같은 행의
        // 모든 동시 갱신이 대상이고, 락이 그 전부를 한 번에 닫는다.
        //
        // 데드락 없음: 이 트랜잭션은 사용자 행을 **가장 먼저** 잠그고, 그 뒤에 그 사용자의 `social_accounts` 행과
        // [UserWithdrawnEvent] 리스너의 bulk DELETE가 건드리는 `story_submissions`·`story_drafts`·`device_push_tokens`·
        // `user_notifications` 행을 잠근다. 지갑 락은 잡지 않는다. 지갑 락(KNK-587 순서 규칙)은
        // [com.knk.manyak.credit.service.CreditWalletService]에만 있고 그걸 잡는 경로(redeem 등)는 모두 사용자 행을 먼저
        // 잡는다. 위 네 테이블을 잠그는 다른 경로도 사용자 행을 먼저 잡거나(제출·초안·토큰 등록·알림 기록) 사용자 행을
        // 기다리지 않는다(스토리 삭제·무효 토큰 삭제·읽음 처리). 전 경로가 users → 나머지 한 방향이라 교차 대기 고리가 생기지 않는다.
        val user = userRepository.findByIdForUpdate(id)
            ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "유효하지 않은 인증입니다.")
        // 잠금 후 재검사. 해석 계층(CurrentUserIdArgumentResolver)이 DELETED 토큰을 이미 401로 끊지만, 필터 통과
        // 직후 다른 요청의 탈퇴가 커밋되는 경합에서는 이게 마지막 방어선이다. 여기서 막지 않으면 두 번째 탈퇴가
        // `withdrawnFromStatus`를 DELETED로 덮어써 "정지였다"는 승계 근거를 지운다.
        // 정지(SUSPENDED) 계정의 탈퇴는 계속 허용해야 하므로(앱 심사 요건) `requireActiveStatus`는 쓰지 않는다.
        if (user.status == UserStatus.DELETED) {
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "유효하지 않은 인증입니다.")
        }
        val now = Instant.now()
        // 상태를 덮어쓰기 전에 남긴다. 정지 회원의 탈퇴도 허용하되(앱 심사 요건), 재가입 계정이 제재를
        // 물려받아야 하기 때문이다(KNK-1053) — DELETED로 덮고 나면 정지였다는 사실을 복원할 방법이 없다.
        user.withdrawnFromStatus = user.status
        user.status = UserStatus.DELETED
        user.deletedAt = now
        user.nickname = ANONYMIZED_NICKNAME
        user.profileImageUrl = null
        user.profileThumbnailBase64 = null
        // 이메일은 지우고 provider_user_id는 남긴다: 이메일은 그 자체로 연락 가능한 개인정보라 파기 대상이지만,
        // provider_user_id는 제공자 없이는 누구인지 알 수 없는 pseudonymous ID이고 재가입 매칭 키다.
        val socials = socialAccountRepository.findByUserId(id)
        // 연동을 끊기 전에 판정한다. 탈퇴 직전에 Apple 활성 연동이 있던 회원만 철회 대상이다(ACCOUNT 4-1-14).
        val apple = socials.firstOrNull { it.provider == SocialProvider.APPLE && it.deletedAt == null }
        val appleSubject = apple?.providerUserId
        // 저장된 갱신 토큰은 연동을 끊기 전에 복호화해 이벤트에 담고 컬럼은 지운다. 복호화에 실패하면 코드 경로로 넘어간다.
        val storedAppleRefreshToken = apple?.appleRefreshToken?.let(appleTokenCipher::decrypt)
        // 알림의 가입 경로. 연동을 끊기 전에 활성 연동 중 가장 먼저 연결된 것을 고른다(같은 시각이면 먼저 저장된 행).
        val signupProvider = socials.filter { it.deletedAt == null }.minWithOrNull(compareBy({ it.connectedAt }, { it.id }))?.provider
        socials.forEach { social ->
            social.deletedAt = now
            social.email = null
            social.appleRefreshToken = null
        }
        // 다른 모듈의 회원 데이터 삭제. 동기 리스너가 이 트랜잭션 안에서 story(제출본, 초안) 다음 push(토큰, 알림 내역)
        // 순서로 지우고, 실패하면 예외가 여기로 전파돼 탈퇴 전체가 롤백된다. 알림 내역을 제출본보다 뒤에 지우는 순서는
        // 검수 완료 알림 기록과 겹칠 때 회원 행 잠금(MODERATION 5-2-1)에 이은 2차 방어다(NOTIFICATION 4-1-19 "탈퇴와의 순서",
        // [UserWithdrawnEvent] 참조).
        // push 리스너가 flush+clear 하므로 엔티티 수정은 모두 이 앞에서 한다(뒤에서 바꾼 user·social 변경은 조용히 유실된다).
        events.publishEvent(UserWithdrawnEvent(id))
        refreshTokenStore.revokeAllForUser(id)
        // 커밋 뒤 비동기로 철회한다(AppleTokenRevocationListener). 저장된 토큰이 있으면 교환 없이 그 토큰을 쓴다. 응답은 기다리지 않고 롤백되면 실행하지 않는다.
        // Apple 연동이 없는 회원의 코드는 무시한다. 코드가 없으면 철회기가 WARN만 남긴다.
        if (appleSubject != null) {
            events.publishEvent(
                AppleTokenRevocationRequested(user.publicId.toString(), appleAuthorizationCode, appleSubject, storedAppleRefreshToken),
            )
        }
        // 롤백되면 보내지 않는다(AFTER_COMMIT). 닉네임은 담지 않는다.
        events.publishEvent(AccountWithdrawn(signupProvider, request))
        analytics.withdrawalSucceeded(
            user.publicId.toString(), ChronoUnit.DAYS.between(user.createdAt, now),
            user.withdrawnFromStatus == UserStatus.SUSPENDED,
        )
    }

    companion object {
        const val ANONYMIZED_NICKNAME = "탈퇴한 사용자"
    }
}
