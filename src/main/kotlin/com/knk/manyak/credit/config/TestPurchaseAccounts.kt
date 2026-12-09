package com.knk.manyak.credit.config

import java.util.UUID

/**
 * 운영에서 본인의 테스트 구매를 적립할 회원 공개 식별자 목록(5-1-4, 6-3). App Store Sandbox와 Google Play 테스트 구매가 함께 쓴다.
 * 콤마로 나눈 각 값이 표준 소문자 UUID여야 한다. 비었거나 하나라도 아니면 빈 집합(그 제공자의 운영 테스트 구매 모두 거절)이고 기동은 정상이다.
 */
internal fun parseTestPurchaseAccounts(raw: String): Set<UUID> {
    if (raw.isBlank()) return emptySet()
    val ids = raw.split(",").map { token ->
        val value = token.trim()
        runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString() == value } ?: return emptySet()
    }
    return ids.toSet()
}
