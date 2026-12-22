package com.knk.manyak.global.error

import org.springframework.http.HttpStatusCode
import org.springframework.web.server.ResponseStatusException

/**
 * 앱 수준 에러 코드를 응답 바디(`ApiErrorResponse.code`)에 실어 보내기 위한 [ResponseStatusException].
 *
 * 같은 HTTP status(예: 402)라도 사유가 다르면 바디 `code`로 구분한다(프론트 분기용). [GlobalExceptionHandler]가
 * 이 [errorCode]를 우선 사용하고, 일반 [ResponseStatusException]이면 기존대로 `status.name`을 코드로 쓴다.
 *
 * [reportable]이 false인 5xx는 원인이 이미 다른 로그에 남은 예상된 응답이다. Sentry로 보내지 않고 스택 없이 DEBUG 한 줄만 남긴다.
 * 지금은 검색 저장소 장애 중 커서 요청의 503(STORY 5-3-8)과 Google Play와 App Store 구매 적립의 결제 미설정 503(PAYMENT 5-3-8)만 쓴다.
 * 다른 5xx에 쓰려면 스펙부터 정한다.
 */
class CodedResponseStatusException(
    status: HttpStatusCode,
    val errorCode: String,
    reason: String,
    cause: Throwable? = null,
    val details: List<ApiErrorDetail> = emptyList(),
    val reportable: Boolean = true,
) : ResponseStatusException(status, reason, cause)

/** 바디 `code`로 노출하는 앱 수준 에러 코드. 프론트가 이 값으로 분기하므로 문자열을 임의로 바꾸지 않는다(와이어 계약). */
object ApiErrorCodes {
    /** 최소 버전보다 낮은 앱의 요청(426, ACCOUNT 4-2-1). 앱은 닫을 수 없는 업데이트 화면을 띄운다. */
    const val APP_UPDATE_REQUIRED = "APP_UPDATE_REQUIRED"

    /** AI 내용 거절(422): 입력 내용을 고쳐 새 요청으로 생성해야 한다. */
    const val CONTENT_REJECTED = "CONTENT_REJECTED"

    const val ADMIN_ACCOUNT_PROTECTED = "ADMIN_ACCOUNT_PROTECTED"

    /** 409: 신고 처리에서 공개 중단할 수 없는 스토리에 TAKEN_DOWN(MODERATION 5-3-2). */
    const val STORY_NOT_TAKEDOWNABLE = "STORY_NOT_TAKEDOWNABLE"

    /** 409: 신고 처리에서 삭제되지 않은 스토리에 STORY_DELETED(MODERATION 5-3-2). */
    const val STORY_NOT_DELETED = "STORY_NOT_DELETED"
    const val IDEMPOTENCY_KEY_CONFLICT = "IDEMPOTENCY_KEY_CONFLICT"
    const val CHAT_TURN_IN_PROGRESS = "CHAT_TURN_IN_PROGRESS"
    const val CHAT_TURN_STALE = "CHAT_TURN_STALE"
    const val CHAT_ENDED = "CHAT_ENDED"
    const val DRAFT_LIMIT_EXCEEDED = "DRAFT_LIMIT_EXCEEDED"
    const val DRAFT_PAYLOAD_TOO_LARGE = "DRAFT_PAYLOAD_TOO_LARGE"
    const val DRAFT_VERSION_CONFLICT = "DRAFT_VERSION_CONFLICT"
    const val CUSTOM_GENRE_NOT_ALLOWED = "CUSTOM_GENRE_NOT_ALLOWED"
    const val INVALID_GENRE = "INVALID_GENRE"
    const val CONSENT_TOKEN_INVALID = "CONSENT_TOKEN_INVALID"
    const val CONSENT_REQUIRED_MISSING = "CONSENT_REQUIRED_MISSING"
    const val CONSENT_REQUIRED = "CONSENT_REQUIRED"

    /** 검수 제출(400): base64 이미지와 입력 JSON의 합계 예산 초과. */
    const val IMAGES_TOO_LARGE = "IMAGES_TOO_LARGE"

    /** 문서 동의(400): 제출한 버전이 현행 요구 버전과 다르다. */
    const val CONSENT_VERSION_MISMATCH = "CONSENT_VERSION_MISMATCH"

    /** 회원 크레딧 잔액 부족(402). 게스트 체험 한도와 구분한다. */
    const val INSUFFICIENT_CREDIT = "INSUFFICIENT_CREDIT"

    /** 게스트 체험 한도 소진(402). 크레딧 부족과 구분한다. */
    const val GUEST_TRIAL_LIMIT_EXCEEDED = "GUEST_TRIAL_LIMIT_EXCEEDED"

    /** 초대 코드 입력(409): 자기 자신의 코드를 제출했다. 재제출과 구분한다(스펙 §4-3-7, KNK-567). */
    const val INVITE_SELF_CODE = "INVITE_SELF_CODE"

    /** 초대 코드 입력(409): 계정당 평생 1회 자격을 이미 소진한 재제출이다(스펙 §4-3-7, KNK-567). */
    const val INVITE_ALREADY_REDEEMED = "INVITE_ALREADY_REDEEMED"

    /**
     * 초대 코드 입력(409): 초대자가 탈퇴한 회원이다(KNK-1053). 탈퇴해도 `invite_code`는 지우지 않으므로
     * 코드 자체는 매칭되고(404 아님), 사유를 구분해 안내한다.
     */
    const val INVITE_INVITER_WITHDRAWN = "INVITE_INVITER_WITHDRAWN"

    /** 초대 코드 입력(409): 초대자가 정지 상태라 지금은 쓸 수 없는 코드다(KNK-1053). 탈퇴와 구분한다. */
    const val INVITE_INVITER_UNAVAILABLE = "INVITE_INVITER_UNAVAILABLE"

    /**
     * 초대 코드 입력(409): 초대자가 제출자보다 나중에 가입한 회원이다(KNK-1404). 가입 순서는 보상 신원 id로 비교해
     * 상호·순환 등록을 막는다.
     */
    const val INVITE_INVITER_NEWER = "INVITE_INVITER_NEWER"

    /**
     * 이미지 연결(400): presign으로 받은 객체 키에 아직 파일이 올라오지 않았다(KNK-1126).
     * 클라이언트가 PUT을 마친 뒤 다시 부르면 되는 상태라, 형식 오류(같은 400)와 구분해 코드로 알린다.
     */
    const val UPLOAD_NOT_FOUND = "UPLOAD_NOT_FOUND"

    /**
     * 닉네임 변경(409): 정규화 기준(소문자·공백 제거)으로 이미 쓰는 닉네임이다(KNK-1147, 정책 KNK-1146).
     * 대소문자·공백만 다른 값도 같은 것으로 본다 — 사칭·혼동을 막는 게 유일성의 목적이다.
     */
    const val NICKNAME_TAKEN = "NICKNAME_TAKEN"

    /**
     * 알림 수신 동의(400): 야간 광고 수신은 광고 수신 동의 없이 단독으로 켤 수 없다(KNK-1132, 정책 KNK-1129).
     * 야간 동의는 광고 동의의 확장이라, 광고를 끈 채 야간만 켠 상태는 발송 판정에서 의미가 없다.
     */
    const val NIGHT_PUSH_REQUIRES_MARKETING = "NIGHT_PUSH_REQUIRES_MARKETING"

    /**
     * 계정 연동(403): 이미 연동된 provider로의 재인증에 실패했다(KNK-739).
     * 토큰 무효·sub 불일치·미연동 provider·오래된 토큰을 사유 구분 없이 이 코드로 묶는다(계정 존재 여부 비노출).
     * 세션은 유효하므로 401이 아니다 — 401로 내면 클라이언트가 세션 만료로 오인해 로그아웃한다.
     */
    const val REAUTH_FAILED = "REAUTH_FAILED"

    /** 계정 연동(403): 연동하려는 소셜 ID 토큰 자체가 무효다(서명·만료·issuer·audience). 재인증 실패와 구분한다. */
    const val SOCIAL_TOKEN_INVALID = "SOCIAL_TOKEN_INVALID"

    /** 계정 연동(409): 그 소셜 계정이 이미 다른 회원에게 연동돼 있다. 합치는 것은 merge라 범위 밖이다(스펙 §4-5). */
    const val SOCIAL_ACCOUNT_LINKED_TO_OTHER_USER = "SOCIAL_ACCOUNT_LINKED_TO_OTHER_USER"

    /** 계정 연동(409): 내 계정에 그 provider가 이미(다른 소셜 계정으로) 연동돼 있다. 교체는 해제가 필요한데 범위 밖이다. */
    const val PROVIDER_ALREADY_LINKED = "PROVIDER_ALREADY_LINKED"

    /**
     * 계정 연동(409): 탈퇴한 계정에 연결됐던 소셜 계정이라 연동 대상이 아니다(KNK-1053).
     * 그 신원으로 **로그인**은 여전히 가능하다(재가입 경로가 받는다) — 막히는 건 다른 계정에 붙이는 것뿐이다.
     */
    const val SOCIAL_ACCOUNT_WITHDRAWN = "SOCIAL_ACCOUNT_WITHDRAWN"

    /** 작성자 차단(400): 요청자 본인의 스토리로 차단을 요청했다(MODERATION 4-2-11). */
    const val CANNOT_BLOCK_SELF = "CANNOT_BLOCK_SELF"

    /** 작성자 차단(400): 게스트 소유, 공식 계정, 탈퇴한 작성자의 스토리라 차단할 수 없다(MODERATION 4-2-11). */
    const val AUTHOR_NOT_BLOCKABLE = "AUTHOR_NOT_BLOCKABLE"

    /**
     * 차단한 작성자(404): 읽을 수 있는 스토리지만 요청 회원이 그 작성자를 차단했다(STORY 4-2-7, CHAT 4-2-2).
     * `code`로 나누지 않는 클라이언트는 `NOT_FOUND`와 같은 404로 처리한다.
     */
    const val AUTHOR_BLOCKED = "AUTHOR_BLOCKED"
}
