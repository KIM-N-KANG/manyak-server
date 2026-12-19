package com.knk.manyak.chat.share

import com.knk.manyak.chat.dto.ChatShareResponse
import com.knk.manyak.chat.dto.ChatShareTurnResponse
import java.security.MessageDigest

/**
 * 공유 검수 대상 글의 해시와 크기(KNK-2500, CHAT BACKEND 4-1-9, 4-1-10).
 *
 * 해시는 턴의 사용자 입력과 AI 출력(실시간 이미지 마커를 뺀 글)만으로 만든다. 제목, 프롤로그, 도달 엔딩 이름은
 * 스토리 데이터라 스토리 검수를 따로 거치고 열람자에 따라 현재 값이나 공개본으로 달라지므로 넣지 않는다.
 */
object ChatShareReviewContent {
    const val MAX_TURNS = 300
    const val MAX_CODE_POINTS = 250_000

    fun hash(turns: List<ChatShareTurnResponse>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("v1".toByteArray())
        turns.forEach { turn ->
            listOf(turn.userInput, turn.aiOutput).forEach { text ->
                val bytes = text.toByteArray(Charsets.UTF_8)
                // 길이를 앞에 붙여 경계가 다른 두 입력이 같은 바이트열이 되지 않게 한다.
                digest.update("|${bytes.size}:".toByteArray())
                digest.update(bytes)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** AI 계약 v2의 글자 수. 제목, 프롤로그와 모든 턴의 세 글을 코드 포인트로 합한다(null은 0). */
    fun codePoints(content: ChatShareResponse): Long =
        count(content.storyTitle) + count(content.prologue) +
            content.turns.sumOf { count(it.userInput) + count(it.aiOutput) + count(it.reachedEnding) }

    fun exceedsLimit(content: ChatShareResponse): Boolean =
        content.turns.size > MAX_TURNS || codePoints(content) > MAX_CODE_POINTS

    private fun count(text: String?): Long = text?.let { it.codePointCount(0, it.length).toLong() } ?: 0L
}
