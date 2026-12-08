package com.knk.manyak.global.observability

/**
 * 요청 플랫폼 판정(ACCOUNT 결정 22). 플랫폼 헤더의 알려진 값 > 앱 버전 헤더가 있으면 Android(헤더를 보내지 않는 옛 Android 앱) > unknown.
 * 모르는 값은 헤더가 없는 것으로 보고 요청은 막지 않는다. 로그 MDC와 강제 업데이트 판정이 같은 규칙을 쓴다.
 */
object RequestPlatform {
    private val KNOWN = setOf("ios", "android", "web")

    fun resolve(platformHeader: String?, appVersionHeader: String?): String =
        platformHeader?.takeIf { it in KNOWN } ?: appVersionHeader?.let { "android" } ?: RequestCorrelationFilter.UNKNOWN
}
