package com.knk.manyak.global.security

import jakarta.servlet.http.HttpServletRequest

/** [OptionalJwtAuthenticationFilter]가 판정하는 앱 체인의 인증 수준. */
enum class AppAuthLevel {
    /** 유효한 토큰만 회원, 토큰이 없거나 무효이면 게스트(익명). */
    OPTIONAL,

    /** 토큰이 없으면 게스트, 유효한 앱 토큰이면 회원, 그 밖의 토큰은 401(CHAT 4-2-1, STORY 4-2-1). */
    GUEST_ALLOWED,
}

/**
 * 선택과 게스트 허용 경로에서 인증 필터가 정한 요청자. 요청 속성 [ATTRIBUTE]에 남는다.
 *
 * [guest]는 유효한 앱 접근 토큰이 없는 요청이다. 게스트 요청의 상한(백엔드 1-8 요청 제한)은 이 값만 보고,
 * 회원([guest]가 false)은 같은 주소에서 와도 세지 않는다. 탈퇴 계정의 토큰처럼 이 판정 뒤에 거절되는 요청도 있으므로
 * 이 값은 인증 필터 다음 단계에서 읽는다. 요청 속성은 서버 코드만 쓰고 클라이언트 입력으로는 만들 수 없다.
 * 두 수준 밖의 경로에는 속성이 없다.
 */
data class AppRequester(val authLevel: AppAuthLevel, val guest: Boolean) {
    companion object {
        val ATTRIBUTE: String = AppRequester::class.java.name

        fun of(request: HttpServletRequest): AppRequester? = request.getAttribute(ATTRIBUTE) as? AppRequester
    }
}
