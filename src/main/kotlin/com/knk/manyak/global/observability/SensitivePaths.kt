package com.knk.manyak.global.observability

/**
 * 요청 경로에 든 비밀 토큰을 지운다. 공유 토큰(`/api/v1/shares/{shareId}`)은 검수가 승인되면 그 자체로 열람 권한이라
 * 로그, 트레이스, Sentry에 원문을 남기지 않는다(KNK-2500, CHAT BACKEND 4-1-9).
 */
object SensitivePaths {
    private val SHARE = Regex("/api/v1/shares/[^/?#]+")
    private const val SHARE_TEMPLATE = "/api/v1/shares/{shareId}"

    /** 경로나 URL에서 공유 토큰을 경로 템플릿으로 바꾼다. 해당 없으면 그대로 돌려준다. */
    fun mask(pathOrUrl: String): String = SHARE.replace(pathOrUrl, Regex.escapeReplacement(SHARE_TEMPLATE))
}
