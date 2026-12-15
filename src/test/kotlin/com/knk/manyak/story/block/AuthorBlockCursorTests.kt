package com.knk.manyak.story.block

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** MODERATION 4-1-16 내 차단 목록 커서 형식. */
class AuthorBlockCursorTests {
    private fun b64(raw: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray())

    @Test fun `커서는 접두와 epoch 나노초와 공개 식별자를 패딩 없는 Base64URL로 싣고 그대로 되읽는다`() {
        val at = Instant.parse("2026-12-14T09:30:00.123456Z")
        val id = UUID.fromString("16fd2706-8baf-433b-82eb-8c7fada847da")
        val cursor = AuthorBlockCursor.encode(at, id)
        assertThat(cursor).isEqualTo(b64("b:1797240600123456000:16fd2706-8baf-433b-82eb-8c7fada847da")).doesNotContain("=")
        assertThat(AuthorBlockCursor.decode(cursor)).isEqualTo(AuthorBlockCursor.Position(at, id))
    }

    @Test fun `1970년 이전 시각도 되읽는다`() {
        val at = Instant.parse("1969-12-31T23:59:59.999999Z")
        val id = UUID.randomUUID()
        assertThat(AuthorBlockCursor.decode(AuthorBlockCursor.encode(at, id)).blockedAt).isEqualTo(at)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "%%%", // Base64가 아님
            "B64:c:1:16fd2706-8baf-433b-82eb-8c7fada847da", // 접두 다름
            "B64:b:1", // 구성 요소 2개
            "B64:b:1:2:16fd2706-8baf-433b-82eb-8c7fada847da", // 구성 요소 4개
            "B64:b:1.5:16fd2706-8baf-433b-82eb-8c7fada847da", // 정수 아님
            "B64:b:1:not-a-uuid", // UUID 아님
            "B64:b:1:1-1-1-1-1", // 표준 형식이 아닌 UUID
            "B64:", // 빈 값
        ],
    )
    fun `형식이 맞지 않는 커서는 400이다`(input: String) {
        val cursor = if (input.startsWith("B64:")) b64(input.removePrefix("B64:")) else input
        assertThatThrownBy { AuthorBlockCursor.decode(cursor) }
            .isInstanceOfSatisfying(ResponseStatusException::class.java) { assertThat(it.statusCode.value()).isEqualTo(400) }
    }
}
