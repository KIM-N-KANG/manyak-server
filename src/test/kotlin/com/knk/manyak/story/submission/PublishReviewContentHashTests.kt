package com.knk.manyak.story.submission

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.security.MessageDigest

/** 반려 재사용의 내용 해시 v1 경계(MODERATION 4-1-14, 5-5-11 해시 경계). */
class PublishReviewContentHashTests {
    private val mapper: ObjectMapper = jacksonObjectMapper()
    private fun hash(json: String) = PublishReviewContentHash.of(mapper.readTree(json), mapper)
    private val base = """{"title":"제목","oneLineIntro":"한 줄","characters":[{"name":"가","images":[]},{"name":"나","images":[]}]}"""

    @Test fun `값이 없는 필드와 null은 같은 해시다`() {
        assertThat(hash("""{"title":"제목","oneLineIntro":null,"characters":[]}""")).isEqualTo(hash("""{"title":"제목","characters":[]}"""))
    }

    @Test fun `null과 빈 문자열은 다른 해시다`() {
        assertThat(hash("""{"title":"제목","oneLineIntro":null}""")).isNotEqualTo(hash("""{"title":"제목","oneLineIntro":""}"""))
    }

    @Test fun `배열 순서는 해시에 들어가고 키 순서는 들어가지 않는다`() {
        val swapped = """{"title":"제목","oneLineIntro":"한 줄","characters":[{"name":"나","images":[]},{"name":"가","images":[]}]}"""
        val reordered = """{"characters":[{"images":[],"name":"가"},{"name":"나","images":[]}],"oneLineIntro":"한 줄","title":"제목"}"""
        assertThat(hash(base)).isNotEqualTo(hash(swapped))
        assertThat(hash(base)).isEqualTo(hash(reordered))
    }

    @Test fun `제출본과 스토리 식별자는 해시에 들어가지 않는다`() {
        val withIds = base.dropLast(1) + ""","submissionId":"a","storyId":"b"}"""
        assertThat(hash(withIds)).isEqualTo(hash(base))
    }

    @Test fun `v1 접두를 붙인 키 정렬 compact UTF-8 JSON의 SHA-256 16진수 64자다`() {
        val expected = "v1:" + """{"characters":null,"description":null,"genres":null,"mainEvents":null,"oneLineIntro":null,""" +
            """"protagonistName":null,"startSettings":null,"storySettings":null,"thumbnailUrl":null,"title":"제목"}"""
        val digest = MessageDigest.getInstance("SHA-256").digest(expected.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        assertThat(hash("""{"title":"제목"}""")).isEqualTo(digest).hasSize(64)
    }
}
