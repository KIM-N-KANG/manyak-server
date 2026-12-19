package com.knk.manyak.chat.service

import java.net.URI

/**
 * AI 출력 본문의 이미지 마커(`[[URL]]`) 가운데 채팅 실시간 이미지(`chat-images/` 경로)를 다룬다.
 *
 * 공유 열람과 공유 검수는 실시간 이미지 마커를 뺀 글을 쓴다(KNK-2500, CHAT BACKEND 4-1-10, 결정 31). 인물 이미지
 * 마커는 스토리 쪽 이미지라 그대로 둔다.
 */
internal object RealtimeImageMarkers {
    val MARKER = Regex("\\[\\[([^\\]\\r\\n]+)]]")

    fun isRealtimeUrl(url: String): Boolean = try {
        URI(url).path.orEmpty().split('/').contains("chat-images")
    } catch (_: Exception) {
        url.contains("chat-images/")
    }

    /** 실시간 이미지 마커만 있는 줄은 줄째 빼고, 다른 글과 같은 줄에 있으면 마커만 뺀다. */
    fun strip(text: String): String {
        if (!text.contains("chat-images")) return text
        return text.split("\n").mapNotNull { line ->
            val stripped = MARKER.replace(line) { match -> if (isRealtimeUrl(match.groupValues[1])) "" else match.value }
            if (stripped == line) line else stripped.takeUnless { it.isBlank() }
        }.joinToString("\n")
    }
}
