package com.knk.manyak.auth.event

/**
 * 탈퇴 직전에 Apple 활성 연동이 있던 회원의 Apple 토큰 철회 요청(KNK-2363, ACCOUNT 4-1-14).
 * [appleSubject]는 그 연동의 제공자 쪽 식별자(`sub`)로, 교환 응답의 `id_token`과 대조해 남의 코드를 거른다.
 * 인가 코드가 문자열로 찍히지 않게 data class로 두지 않는다.
 */
class AppleTokenRevocationRequested(val userPublicId: String, val authorizationCode: String?, val appleSubject: String)
