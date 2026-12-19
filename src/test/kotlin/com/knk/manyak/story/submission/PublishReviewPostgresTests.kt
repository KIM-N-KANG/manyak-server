package com.knk.manyak.story.submission

import com.knk.manyak.support.SharedPostgres
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import tools.jackson.databind.ObjectMapper
import java.util.UUID

/**
 * 실제 PostgreSQL에서 V136(간편 제작 공개 검수)의 채움과 체크 제약, 소유 회원 없는 행의 관리자 조회를 확인한다
 * (MODERATION 5-5-11 저장소 제약, 5-5-12 마이그레이션). 테스트 프로필의 H2는 Flyway를 건너뛰어 이 검증을 대신하지 못한다.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PublishReviewPostgresTests {
    private lateinit var jdbc: JdbcTemplate
    private lateinit var flyway: Flyway
    private var owner = 0L
    private val stories = mutableMapOf<String, Long>()

    @BeforeAll fun migrate() {
        val ds = SharedPostgres.database(SharedPostgres.POSTGRES_17)
        jdbc = JdbcTemplate(ds)
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").target("134").load().migrate()
        owner = jdbc.queryForObject("INSERT INTO users(public_id, nickname) VALUES (?, '작가') RETURNING id", Long::class.java, UUID.randomUUID())!!
        // 마이그레이션 전 데이터: 검수받지 않은 간편 제작 비공개본, 승인 이력이 있는 간편 제작 비공개본, 공개본, 삭제본, 일반 제작 비공개본.
        stories["unreviewedPrivate"] = story("PRIVATE", simple = true)
        stories["approvedPrivate"] = story("PRIVATE", simple = true).also {
            jdbc.update("""INSERT INTO story_submissions(public_id, user_id, story_id, kind, payload, input_form, status, decided_at)
                VALUES (?, ?, ?, 'UPDATE', '{}', '{}', 'APPROVED', now())""", UUID.randomUUID(), owner, it)
        }
        stories["takenDownPrivate"] = story("PRIVATE", simple = true).also {
            jdbc.update("UPDATE stories SET taken_down_at = now(), takedown_reason = 'ETC', takedown_reason_detail = '사유' WHERE id = ?", it)
        }
        stories["simplePublic"] = story("PUBLIC", simple = true)
        stories["deletedPrivate"] = story("PRIVATE", simple = true).also { jdbc.update("UPDATE stories SET deleted_at = now() WHERE id = ?", it) }
        stories["generalPrivate"] = story("PRIVATE", simple = false)
        flyway = Flyway.configure().dataSource(ds).locations("classpath:db/migration").load()
        flyway.migrate()
    }

    private fun story(visibility: String, simple: Boolean): Long {
        val id = jdbc.queryForObject("INSERT INTO stories(public_id, user_id, title, visibility) VALUES (?, ?, '제목', ?) RETURNING id",
            Long::class.java, UUID.randomUUID(), owner, visibility)!!
        if (simple) jdbc.update("INSERT INTO story_creation_sessions(user_id, status, story_id) VALUES (?, 'STORY_CREATED', ?)", owner, id)
        return id
    }
    private fun flag(key: String) = jdbc.queryForObject("SELECT publish_review_status FROM stories WHERE id = ?", String::class.java, stories.getValue(key))

    @Test fun `마이그레이션은 검수받지 않은 간편 제작 비공개본만 REQUIRED로 채우고 다시 실행해도 같다`() {
        assertThat(flag("unreviewedPrivate")).isEqualTo("REQUIRED")
        assertThat(flag("takenDownPrivate")).isEqualTo("REQUIRED")
        assertThat(flag("approvedPrivate")).isNull()
        assertThat(flag("simplePublic")).isNull()
        assertThat(flag("deletedPrivate")).isNull()
        assertThat(flag("generalPrivate")).isNull()

        // 승인으로 지운 표시는 재실행이 되살리지 않는다(승인 제출본이 있어 제외). 이미 채운 값도 그대로다.
        val fill = java.io.File("src/main/resources/db/migration/V136__simple_story_publish_review.sql").readText()
            .substringAfter("-- 4)").substringAfter("\n").substringAfter("\n")
        jdbc.update("UPDATE stories SET publish_review_status = 'REJECTED' WHERE id = ?", stories.getValue("unreviewedPrivate"))
        assertThat(jdbc.update(fill)).isEqualTo(0)
        assertThat(flag("unreviewedPrivate")).isEqualTo("REJECTED")
        jdbc.update("UPDATE stories SET publish_review_status = 'REQUIRED' WHERE id = ?", stories.getValue("unreviewedPrivate"))
    }

    @Test fun `REQUIRED와 REJECTED는 공개가 될 수 없고 정해지지 않은 값은 거절한다`() {
        val id = story("PRIVATE", simple = true)
        for (value in listOf("REQUIRED", "REJECTED")) {
            jdbc.update("UPDATE stories SET publish_review_status = ? WHERE id = ?", value, id)
            assertThatThrownBy { jdbc.update("UPDATE stories SET visibility = 'PUBLIC' WHERE id = ?", id) }
                .hasMessageContaining("ck_stories_publish_review_private")
        }
        jdbc.update("UPDATE stories SET publish_review_status = 'PENDING', visibility = 'PUBLIC' WHERE id = ?", id)
        assertThatThrownBy { jdbc.update("UPDATE stories SET publish_review_status = 'WAITING', visibility = 'PRIVATE' WHERE id = ?", id) }
            .hasMessageContaining("ck_stories_publish_review_status")
    }

    @Test fun `회원 없는 행과 해시와 일괄 검수 표시는 PUBLISH 행에만 허용한다`() {
        val id = story("PUBLIC", simple = true)
        fun insert(kind: String, user: Long?, hash: String?, backfill: Boolean, storyId: Long? = id) = jdbc.update(
            """INSERT INTO story_submissions(public_id, user_id, story_id, kind, payload, input_form, status, decided_at, content_hash, backfill)
               VALUES (?, ?, ?, ?, '{}', '{}', 'REJECTED', now(), ?, ?)""", UUID.randomUUID(), user, storyId, kind, hash, backfill)
        assertThatThrownBy { insert("UPDATE", null, null, false) }.hasMessageContaining("ck_story_submissions_owner")
        assertThatThrownBy { insert("CREATE", owner, "a".repeat(64), false, null) }.hasMessageContaining("ck_story_submissions_content_hash")
        assertThatThrownBy { insert("UPDATE", owner, null, true) }.hasMessageContaining("ck_story_submissions_backfill")
        assertThatThrownBy { insert("DRAFT", owner, null, false) }.hasMessageContaining("story_submissions_kind_check")
        assertThat(insert("PUBLISH", null, "a".repeat(64), true)).isEqualTo(1)
        // 미승인 유니크 인덱스는 공개 검수 행에도 걸린다.
        assertThatThrownBy { insert("PUBLISH", owner, null, false) }.hasMessageContaining("uq_story_submissions_unapproved")
        jdbc.update("DELETE FROM story_submissions WHERE story_id = ?", id)
    }

    @Test fun `선점 인덱스는 backfill을 선두로 하고 선점은 새 접수를 먼저 고른다`() {
        val definition = jdbc.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = 'ix_story_submissions_claim'", String::class.java)
        assertThat(definition).contains("(backfill, id, next_attempt_at, dispatched_at)").contains("held_at IS NULL")
        val old = story("PUBLIC", simple = true)
        val fresh = story("PUBLIC", simple = true)
        val oldId = jdbc.queryForObject("""INSERT INTO story_submissions(public_id, user_id, story_id, kind, payload, input_form, status, backfill)
            VALUES (?, NULL, ?, 'PUBLISH', '{}', '{}', 'PENDING', true) RETURNING id""", Long::class.java, UUID.randomUUID(), old)!!
        val freshId = jdbc.queryForObject("""INSERT INTO story_submissions(public_id, user_id, story_id, kind, payload, input_form, status)
            VALUES (?, ?, ?, 'PUBLISH', '{}', '{}', 'PENDING') RETURNING id""", Long::class.java, UUID.randomUUID(), owner, fresh)!!
        val order = jdbc.queryForList("""SELECT id FROM story_submissions WHERE status = 'PENDING' AND held_at IS NULL AND id IN (?, ?)
            ORDER BY backfill, id""", Long::class.java, oldId, freshId)
        assertThat(order).containsExactly(freshId, oldId)
        jdbc.update("DELETE FROM story_submissions WHERE id IN (?, ?)", oldId, freshId)
    }

    @Test fun `소유 회원이 없는 공개 검수 행은 보류 목록에만 나오고 관리자 제출본 목록과 상세에서 빠진다`() {
        val guestStory = jdbc.queryForObject("INSERT INTO stories(public_id, title) VALUES (?, '게스트') RETURNING id", Long::class.java, UUID.randomUUID())!!
        val memberStory = story("PUBLIC", simple = true)
        val guestRow = UUID.randomUUID()
        val memberRow = UUID.randomUUID()
        for ((publicId, user, storyId) in listOf(Triple(guestRow, null, guestStory), Triple(memberRow, owner, memberStory))) {
            jdbc.update("""INSERT INTO story_submissions(public_id, user_id, story_id, kind, payload, input_form, status, held_at, hold_reason)
                VALUES (?, ?, ?, 'PUBLISH', '{}', '{"title":"제목"}', 'PENDING', now(), 'MODEL_CALL_FAILED')""", publicId, user, storyId)
        }
        try {
            val named = NamedParameterJdbcTemplate(jdbc)
            val holds = AdminModerationStore(named).holds(AdminHoldListRequest()).items.associateBy { it.submissionId }
            assertThat(holds.keys).contains(guestRow, memberRow)
            assertThat(holds.getValue(guestRow).ownerId).isNull()
            assertThat(holds.getValue(guestRow).kind).isEqualTo(SubmissionKind.PUBLISH)
            val reads = AdminSubmissionReadRepository(named, ObjectMapper())
            val listed = reads.list(AdminSubmissionListRequest().apply { size = 100 }).items.map { it.submissionId }
            assertThat(listed).contains(memberRow).doesNotContain(guestRow)
            assertThat(reads.summary(guestRow)).isNull()
            assertThat(reads.summary(memberRow)!!.kind).isEqualTo(SubmissionKind.PUBLISH)
        } finally { jdbc.update("DELETE FROM story_submissions WHERE public_id IN (?, ?)", guestRow, memberRow) }
    }

    @Test fun `일괄 검수 대상 조회는 실제 PostgreSQL에서 공개 식별자 목록으로 제한된다`() {
        val store = PublishBackfillStore(jdbc)
        val id = stories.getValue("simplePublic")
        val publicId = jdbc.queryForObject("SELECT public_id FROM stories WHERE id = ?", UUID::class.java, id)!!
        val absent = UUID.randomUUID()
        assertThat(store.targets(setOf(publicId, absent), 10)).containsExactly(id)
        assertThat(store.targets(setOf(absent), 10)).isEmpty()
        assertThat(store.targets(setOf(publicId), 10, listOf(id))).isEmpty()
        assertThat(store.isTarget(id, setOf(publicId))).isTrue()
        assertThat(store.isTarget(id, setOf(absent))).isFalse()
        assertThatThrownBy { store.targets(emptySet(), 10) }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
