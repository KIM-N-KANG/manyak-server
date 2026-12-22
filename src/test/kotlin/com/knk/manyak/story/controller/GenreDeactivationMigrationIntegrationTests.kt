package com.knk.manyak.story.controller

import com.knk.manyak.story.dto.SimpleStoryTagCategory
import com.knk.manyak.story.dto.StoryCreationTagSource
import com.knk.manyak.story.entity.StoryCreationTag
import com.knk.manyak.story.repository.StoryCreationTagRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.client.RestTestClient
import java.util.UUID

/**
 * 제공 장르 "감금" 비활성 마이그레이션(V139)의 효과를 H2에서 같은 SQL로 재현한다.
 * 테스트는 Flyway를 건너뛰므로 실제 PostgreSQL 적용은 gen-db-docs.sh로 확인한다.
 */
class GenreDeactivationMigrationIntegrationTests : IntegrationTest() {
    @Autowired lateinit var client: RestTestClient
    @Autowired lateinit var tags: StoryCreationTagRepository
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var cleaner: DatabaseCleaner

    @BeforeEach fun before() = cleaner.cleanAll()
    @AfterEach fun after() = cleaner.cleanAll()

    private fun tag(name: String, order: Int, source: StoryCreationTagSource = StoryCreationTagSource.PREDEFINED,
                    category: SimpleStoryTagCategory = SimpleStoryTagCategory.GENRE) =
        tags.save(StoryCreationTag(name = name, category = category, tagSource = source, sortOrder = order)).id

    private val migration get() = requireNotNull(
        javaClass.getResourceAsStream("/db/migration/V139__deactivate_genre_gamgeum.sql"),
    ).bufferedReader().use { it.readText() }

    private fun genreNames(query: String? = null): List<String> {
        val body = client.get().uri {
            it.path("/api/v1/stories/genres").apply { if (query != null) queryParam("query", query) }.build()
        }.exchange().expectStatus().isOk.expectBody().returnResult().responseBody!!
        return Regex(""""name":"([^"]+)"""").findAll(body.toString(Charsets.UTF_8))
            .map { it.groupValues[1] }.toList()
    }

    @Test fun `마이그레이션 뒤 감금은 목록과 검색에서 빠지고 선택하면 400이며 되돌림 SQL로 복구된다`() {
        val target = tag("감금", 20)
        tag("가이드버스", 10)
        val custom = tag("감금", 0, source = StoryCreationTagSource.CUSTOM)
        val protagonist = tag("감금", 10, category = SimpleStoryTagCategory.PROTAGONIST)
        assertEquals(listOf("가이드버스", "감금"), genreNames())

        jdbc.execute(migration)

        assertEquals(listOf("가이드버스"), genreNames())
        assertEquals(emptyList<String>(), genreNames("감금"))
        // 행을 지우지 않으므로 기존 세션 참조(ID)는 그대로다. 같은 이름의 CUSTOM과 다른 범주는 대상이 아니다.
        assertEquals(false, tags.findById(target).get().isActive)
        assertEquals(true, tags.findById(custom).get().isActive)
        assertEquals(true, tags.findById(protagonist).get().isActive)

        client.post().uri("/api/v1/stories/simple/storylines")
            .header("X-Manyak-Device-Id", "test-device")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"requestId":"${UUID.randomUUID()}","genreTagIds":[$target],"protagonist":{}}""")
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .jsonPath("$.code").isEqualTo("BAD_REQUEST")
            .jsonPath("$.details.length()").isEqualTo(1)
            .jsonPath("$.details[0].field").isEqualTo("genreTagIds[0]")

        jdbc.execute(ROLLBACK_SQL)
        assertEquals(listOf("가이드버스", "감금"), genreNames())
    }

    companion object {
        // PR 본문의 되돌림 SQL과 같다. 되돌릴 때는 이 문장을 새 마이그레이션으로 낸다.
        private const val ROLLBACK_SQL = "UPDATE story_creation_tags SET is_active = TRUE, updated_at = now() " +
            "WHERE tag_source = 'PREDEFINED' AND tag_type = 'GENRE' AND normalized_name = '감금'"
    }
}
