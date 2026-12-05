package com.knk.manyak.auth.event

/**
 * 탈퇴 직전에 Apple 활성 연동이 있던 회원의 Apple 토큰 철회 요청(KNK-2363, ACCOUNT 4-1-14).
 * 인가 코드가 문자열로 찍히지 않게 data class로 두지 않는다.
 */
class AppleTokenRevocationRequested(val userPublicId: String, val authorizationCode: String?)
