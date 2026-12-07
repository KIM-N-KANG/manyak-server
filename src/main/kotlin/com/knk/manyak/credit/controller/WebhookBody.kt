package com.knk.manyak.credit.controller

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/** 인증 없는 웹훅과 서버 알림의 본문 상한(5-1-5). */
const val WEBHOOK_BODY_LIMIT = 64 * 1024

/**
 * 본문을 [WEBHOOK_BODY_LIMIT]까지만 읽고 넘으면 [message]의 400으로 거절한다. 서명 검증보다 먼저 부른다.
 * 길이 헤더는 빠른 거절에만 쓰고, 헤더가 없는 청크 전송도 상한보다 1바이트 더 읽어 막는다.
 */
internal fun readWebhookBody(request: HttpServletRequest, message: String): ByteArray {
    if (request.contentLengthLong > WEBHOOK_BODY_LIMIT) throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)
    val body = request.inputStream.readNBytes(WEBHOOK_BODY_LIMIT + 1)
    if (body.size > WEBHOOK_BODY_LIMIT) throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)
    return body
}
