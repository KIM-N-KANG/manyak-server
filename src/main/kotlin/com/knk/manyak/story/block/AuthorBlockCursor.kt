package com.knk.manyak.story.block

import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * 내 차단 목록 커서(MODERATION 4-1-16). `b:<차단 시각의 epoch 나노초>:<public_id>`를 패딩 없는 Base64URL로 인코딩한다.
 * 접두, 구성 요소 수, 정수, UUID 중 하나라도 맞지 않으면 400이다. 거절 메시지에 커서 원문을 싣지 않는다.
 */
object AuthorBlockCursor {
    data class Position(val blockedAt: Instant, val blockId: UUID)

    private const val PREFIX = "b"
    private const val NANOS_PER_SECOND = 1_000_000_000L

    fun encode(blockedAt: Instant, blockId: UUID): String {
        val nanos = Math.addExact(Math.multiplyExact(blockedAt.epochSecond, NANOS_PER_SECOND), blockedAt.nano.toLong())
        return Base64.getUrlEncoder().withoutPadding().encodeToString("$PREFIX:$nanos:$blockId".toByteArray(Charsets.UTF_8))
    }

    fun decode(cursor: String): Position {
        val raw = try {
            String(Base64.getUrlDecoder().decode(cursor), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            throw invalid()
        }
        val parts = raw.split(':')
        if (parts.size != 3 || parts[0] != PREFIX) throw invalid()
        val nanos = parts[1].toLongOrNull() ?: throw invalid()
        val blockId = try {
            UUID.fromString(parts[2]).takeIf { it.toString() == parts[2] }
        } catch (_: IllegalArgumentException) {
            null
        } ?: throw invalid()
        return Position(Instant.ofEpochSecond(Math.floorDiv(nanos, NANOS_PER_SECOND), Math.floorMod(nanos, NANOS_PER_SECOND)), blockId)
    }

    private fun invalid() = ResponseStatusException(HttpStatus.BAD_REQUEST, "커서가 올바르지 않습니다.")
}
