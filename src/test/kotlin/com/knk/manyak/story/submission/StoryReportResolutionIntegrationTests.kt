package com.knk.manyak.story.submission

import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** MODERATION 5-5-15 신고 처리, 5-5-10 신고 종결(KNK-2503). */
@RecordApplicationEvents
class StoryReportResolutionIntegrationTests : IntegrationTest() {
    @Autowired lateinit var client: RestTestClient
    @Autowired lateinit var users: UserRepository
    @Autowired lateinit var stories: StoryRepository
    @Autowired lateinit var submissions: StorySubmissionRepository
    @Autowired lateinit var jwt: JwtTokenProvider
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var cleaner: DatabaseCleaner
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var events: ApplicationEvents
    private lateinit var admin: User
    private lateinit var owner: User
    private lateinit var token: String
    private var reporterSeq = 0
    private val base: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(2, ChronoUnit.DAYS)

    @BeforeEach fun setup() {
        cleaner.cleanAll()
        admin = users.save(User(nickname = "관리자"))
        jdbc.update("INSERT INTO admin_accounts(user_id, granted_at) VALUES (?, CURRENT_TIMESTAMP)", admin.id)
        token = jwt.issueAdminToken(admin.publicId)
        owner = users.save(User(nickname = "작가", servicePushEnabled = false))
    }

    private fun story(title: String = "신고된 스토리", visibility: StoryVisibility = StoryVisibility.PUBLIC, deletedAt: Instant? = null, userId: Long? = owner.id) =
        stories.save(Story(userId = userId, title = title, visibility = visibility, deletedAt = deletedAt))

    /** 신고자마다 새 회원을 만들어 `(user_id, story_id)` 유니크를 피한다. 접수 시각은 마이크로초까지 고정한다. */
    private fun report(story: Story, at: Instant, reason: String = "ETC", detail: String? = null): Instant {
        val reporter = users.save(User(nickname = "신고자${++reporterSeq}"))
        jdbc.update("INSERT INTO story_reports(user_id, story_id, reason, detail, created_at) VALUES (?, ?, ?, ?, ?)",
            reporter.id, story.id, reason, detail, Timestamp.from(at))
        return at
    }

    private fun get(uri: String, auth: String? = token) = client.get().uri(uri)
        .also { spec -> auth?.let { spec.header("Authorization", "Bearer $it") } }.exchange()
    private fun resolve(id: Any, body: Map<String, Any?>, auth: String? = token) =
        client.post().uri("/api/v1/admin/moderation/stories/$id/reports/resolve")
            .also { spec -> auth?.let { spec.header("Authorization", "Bearer $it") } }
            .header("Content-Type", "application/json").body(mapper.writeValueAsString(body)).exchange()
    private fun json(response: RestTestClient.ResponseSpec): JsonNode =
        mapper.readTree(response.expectBody(String::class.java).returnResult().responseBody!!)
    private fun count(sql: String) = jdbc.queryForObject(sql, Long::class.java)!!
    private fun open(storyId: Long) = count("SELECT COUNT(*) FROM story_reports WHERE story_id = $storyId AND resolved_at IS NULL")
    private fun body(resolution: String, until: Any?, extra: Map<String, Any?> = emptyMap()) =
        mapOf("resolution" to resolution, "reportedUntil" to until?.toString(), "reason" to "확인 완료") + extra

    @Test fun `세 API는 인증 없음과 앱 토큰을 401로, 역할 없는 관리자 토큰을 403으로 거절한다`() {
        val s = story()
        val app = jwt.issueAccessToken(owner.publicId)
        val roleless = jwt.issueAdminToken(owner.publicId)
        for (auth in listOf(null, app)) {
            get("/api/v1/admin/moderation/reports", auth).expectStatus().isUnauthorized
            get("/api/v1/admin/moderation/stories/${s.publicId}/reports", auth).expectStatus().isUnauthorized
            resolve(s.publicId, body("NO_VIOLATION", base), auth).expectStatus().isUnauthorized
        }
        get("/api/v1/admin/moderation/reports", roleless).expectStatus().isForbidden
        get("/api/v1/admin/moderation/stories/${s.publicId}/reports", roleless).expectStatus().isForbidden
        resolve(s.publicId, body("NO_VIOLATION", base), roleless).expectStatus().isForbidden
    }

    @Test fun `목록은 미처리 신고를 스토리 단위로 묶어 오래된 순으로 보이고 설명과 신고자는 싣지 않는다`() {
        val a = story("A")
        val b = story("B")
        val c = story("C")
        report(a, base, "SPAM", "PRIVATE_DETAIL_MARKER")
        report(a, base.plusSeconds(3600), "INAPPROPRIATE")
        report(b, base.plusSeconds(600))
        report(c, base.minusSeconds(600))
        jdbc.update("UPDATE story_reports SET resolved_at = CURRENT_TIMESTAMP, resolution = 'NO_VIOLATION', resolved_by_user_id = ? WHERE story_id = ?", admin.id, c.id)
        val page = json(get("/api/v1/admin/moderation/reports").expectStatus().isOk)
        assertThat(page["totalElements"].asLong()).isEqualTo(2)
        assertThat(page["items"].toList().map { it["story"]["storyId"].asText() }).containsExactly(a.publicId.toString(), b.publicId.toString())
        val first = page["items"][0]
        assertThat(first["story"]["title"].asText()).isEqualTo("A")
        assertThat(first["story"]["status"].asText()).isEqualTo("PUBLISHED")
        assertThat(first["story"]["visibility"].asText()).isEqualTo("PUBLIC")
        assertThat(first["story"]["takenDownAt"].isNull).isTrue()
        assertThat(first["story"]["deletedAt"].isNull).isTrue()
        assertThat(first["openReportCount"].asLong()).isEqualTo(2)
        assertThat(first["reasonCounts"].properties().associate { it.key to it.value.asLong() })
            .containsExactlyEntriesOf(linkedMapOf("SPAM" to 1L, "INAPPROPRIATE" to 1L, "ETC" to 0L))
        assertThat(Instant.parse(first["oldestReportedAt"].asText())).isEqualTo(base)
        assertThat(Instant.parse(first["latestReportedAt"].asText())).isEqualTo(base.plusSeconds(3600))
        assertThat(first["elapsedSeconds"].asLong()).isGreaterThanOrEqualTo(2 * 24 * 3600L - 5)
        assertThat(page.toString()).doesNotContain("PRIVATE_DETAIL_MARKER", "detail", "신고자")
        val desc = json(get("/api/v1/admin/moderation/reports?order=desc").expectStatus().isOk)
        assertThat(desc["items"].toList().map { it["story"]["storyId"].asText() }).containsExactly(b.publicId.toString(), a.publicId.toString())
        get("/api/v1/admin/moderation/reports?sort=latestReportedAt").expectStatus().isBadRequest
        get("/api/v1/admin/moderation/reports?size=101").expectStatus().isBadRequest
        get("/api/v1/admin/moderation/reports?order=up").expectStatus().isBadRequest
    }

    @Test fun `삭제와 공개 중단된 스토리의 미처리 신고도 목록에 상태와 함께 나온다`() {
        val deleted = story("삭제됨", deletedAt = base)
        report(deleted, base)
        val item = json(get("/api/v1/admin/moderation/reports").expectStatus().isOk)["items"].single()
        assertThat(Instant.parse(item["story"]["deletedAt"].asText())).isEqualTo(base)
    }

    @Test fun `상세는 스토리 상태와 신고 전체를 접수 순으로 보이고 미처리 수와 최근 미처리 시각을 준다`() {
        val s = story("상세")
        report(s, base, "ETC", "원작 문장")
        report(s, base.plusSeconds(10), "SPAM")
        report(s, base.plusSeconds(20), "INAPPROPRIATE")
        jdbc.update("UPDATE story_reports SET resolved_at = CURRENT_TIMESTAMP, resolution = 'NO_VIOLATION', resolved_by_user_id = ? WHERE reason = 'INAPPROPRIATE'", admin.id)
        val detail = json(get("/api/v1/admin/moderation/stories/${s.publicId}/reports").expectStatus().isOk)
        assertThat(detail["storyId"].asText()).isEqualTo(s.publicId.toString())
        assertThat(detail["story"]["storyId"].asText()).isEqualTo(s.publicId.toString())
        assertThat(detail["story"]["title"].asText()).isEqualTo("상세")
        assertThat(detail["story"]["visibility"].asText()).isEqualTo("PUBLIC")
        assertThat(detail["openReportCount"].asLong()).isEqualTo(2)
        assertThat(Instant.parse(detail["latestOpenReportedAt"].asText())).isEqualTo(base.plusSeconds(10))
        assertThat(detail["reports"].toList().map { it["reason"].asText() }).containsExactly("ETC", "SPAM", "INAPPROPRIATE")
        assertThat(detail["reports"][0]["detail"].asText()).isEqualTo("원작 문장")
        assertThat(detail["reports"][1]["detail"].isNull).isTrue()
        assertThat(detail["reports"][2]["resolution"].asText()).isEqualTo("NO_VIOLATION")
        assertThat(detail["reports"][2]["resolvedAt"].isNull).isFalse()
        assertThat(detail["reports"][0]["resolution"].isNull).isTrue()
        assertThat(detail["truncated"].asBoolean()).isFalse()
        assertThat(detail.toString()).doesNotContain("신고자", admin.publicId.toString())

        val deleted = story("삭제", deletedAt = base)
        val gone = json(get("/api/v1/admin/moderation/stories/${deleted.publicId}/reports").expectStatus().isOk)
        assertThat(Instant.parse(gone["story"]["deletedAt"].asText())).isEqualTo(base)
        assertThat(gone["openReportCount"].asLong()).isZero()
        assertThat(gone["latestOpenReportedAt"].isNull).isTrue()
        get("/api/v1/admin/moderation/stories/${UUID.randomUUID()}/reports").expectStatus().isNotFound
        get("/api/v1/admin/moderation/stories/not-a-uuid/reports").expectStatus().isBadRequest
    }

    @Test fun `목록의 마이크로초 시각을 그대로 reportedUntil로 보내면 그 스토리의 미처리가 0이 된다`() {
        val s = story()
        report(s, base.plusNanos(123_456_000))
        val latest = report(s, base.plusSeconds(5).plusNanos(654_321_000))
        val item = json(get("/api/v1/admin/moderation/reports").expectStatus().isOk)["items"].single()
        val latestText = item["latestReportedAt"].asText()
        assertThat(latestText).endsWith(".654321Z")
        assertThat(Instant.parse(latestText)).isEqualTo(latest)
        val result = json(resolve(s.publicId, body("NO_VIOLATION", latestText)).expectStatus().isOk)
        assertThat(result["resolvedCount"].asInt()).isEqualTo(2)
        assertThat(result["remainingOpenCount"].asLong()).isZero()
        assertThat(json(get("/api/v1/admin/moderation/reports").expectStatus().isOk)["totalElements"].asLong()).isZero()
    }

    @Test fun `문제 없음은 스토리를 바꾸지 않고 기준 시각 이하만 종결하며 감사 한 행을 남긴다`() {
        val s = story()
        report(s, base)
        report(s, base.plusSeconds(60))
        val result = json(resolve(s.publicId, body("NO_VIOLATION", base.plusSeconds(30))).expectStatus().isOk)
        assertThat(result["storyId"].asText()).isEqualTo(s.publicId.toString())
        assertThat(result["resolution"].asText()).isEqualTo("NO_VIOLATION")
        assertThat(result["resolvedCount"].asInt()).isEqualTo(1)
        assertThat(result["takenDown"].asBoolean()).isFalse()
        assertThat(result["remainingOpenCount"].asLong()).isEqualTo(1)
        val row = jdbc.queryForMap("SELECT resolution, resolved_by_user_id, resolved_at FROM story_reports WHERE resolved_at IS NOT NULL")
        assertThat(row["resolution"]).isEqualTo("NO_VIOLATION")
        assertThat((row["resolved_by_user_id"] as Number).toLong()).isEqualTo(admin.id)
        assertThat(stories.findById(s.id).orElseThrow().visibility).isEqualTo(StoryVisibility.PUBLIC)
        val audit = jdbc.queryForMap("SELECT action, target_id, reason FROM admin_audit_logs")
        assertThat(audit["action"]).isEqualTo("STORY_REPORTS_RESOLVED")
        assertThat(audit["target_id"]).isEqualTo(s.publicId.toString())
        assertThat(audit["reason"]).isEqualTo("확인 완료")
        assertThat(jdbc.queryForObject("SELECT after_state FROM admin_audit_logs", String::class.java)).contains("NO_VIOLATION", "\"resolvedCount\":1")
        assertThat(count("SELECT COUNT(*) FROM user_notifications")).isZero()
    }

    @Test fun `같은 요청을 다시 보내면 0건으로 200이고 감사를 더 남기지 않는다`() {
        val s = story()
        report(s, base)
        resolve(s.publicId, body("NO_VIOLATION", base)).expectStatus().isOk
        val again = json(resolve(s.publicId, body("NO_VIOLATION", base)).expectStatus().isOk)
        assertThat(again["resolvedCount"].asInt()).isZero()
        assertThat(again["takenDown"].asBoolean()).isFalse()
        assertThat(count("SELECT COUNT(*) FROM admin_audit_logs")).isEqualTo(1)
    }

    @Test fun `공개 중단 결과는 같은 트랜잭션에서 공개 중단하고 두 감사와 알림 이벤트를 남긴다`() {
        val s = story()
        report(s, base)
        val result = json(resolve(s.publicId, body("TAKEN_DOWN", base, mapOf("takedownReasonCode" to "SEXUAL_CONTENT"))).expectStatus().isOk)
        assertThat(result["takenDown"].asBoolean()).isTrue()
        assertThat(result["resolvedCount"].asInt()).isEqualTo(1)
        val saved = stories.findById(s.id).orElseThrow()
        assertThat(saved.visibility).isEqualTo(StoryVisibility.PRIVATE)
        assertThat(saved.takenDownAt).isNotNull()
        assertThat(jdbc.queryForList("SELECT action FROM admin_audit_logs ORDER BY id", String::class.java))
            .containsExactly("STORY_TAKEN_DOWN", "STORY_REPORTS_RESOLVED")
        assertThat(jdbc.queryForObject("SELECT after_state FROM admin_audit_logs WHERE action = 'STORY_TAKEN_DOWN'", String::class.java))
            .contains("확인 완료", "\"resolvedReportCount\":1")
        assertThat(count("SELECT COUNT(*) FROM user_notifications")).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT resolution FROM story_reports", String::class.java)).isEqualTo("TAKEN_DOWN")
    }

    @Test fun `이미 공개 중단된 스토리는 공개 중단을 건너뛰고 신고만 종결한다`() {
        val s = story()
        client.post().uri("/api/v1/admin/moderation/stories/${s.publicId}/takedown").header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json").body("""{"reasonCode":"HATE_SPEECH"}""").exchange().expectStatus().isOk
        report(s, base)
        val before = stories.findById(s.id).orElseThrow().takenDownAt
        val result = json(resolve(s.publicId, body("TAKEN_DOWN", base, mapOf("takedownReasonCode" to "SEXUAL_CONTENT"))).expectStatus().isOk)
        assertThat(result["takenDown"].asBoolean()).isFalse()
        assertThat(result["resolvedCount"].asInt()).isEqualTo(1)
        val saved = stories.findById(s.id).orElseThrow()
        assertThat(saved.takenDownAt).isEqualTo(before)
        assertThat(saved.takedownReason!!.name).isEqualTo("HATE_SPEECH")
        assertThat(count("SELECT COUNT(*) FROM user_notifications")).isEqualTo(1)
    }

    @Test fun `공개 중단할 수 없는 스토리는 STORY_NOT_TAKEDOWNABLE 409이고 아무것도 바꾸지 않는다`() {
        val official = users.save(User(publicId = UUID.fromString(IntegrationTest.OFFICIAL_USER_PUBLIC_ID), nickname = "공식"))
        val targets = listOf(story(userId = official.id), story(userId = null), story(deletedAt = base))
        val takenThenDeleted = story()
        client.post().uri("/api/v1/admin/moderation/stories/${takenThenDeleted.publicId}/takedown").header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json").body("""{"reasonCode":"HATE_SPEECH"}""").exchange().expectStatus().isOk
        jdbc.update("UPDATE stories SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", takenThenDeleted.id)
        val audits = count("SELECT COUNT(*) FROM admin_audit_logs")
        for (s in targets + takenThenDeleted) {
            report(s, base)
            resolve(s.publicId, body("TAKEN_DOWN", base, mapOf("takedownReasonCode" to "SEXUAL_CONTENT")))
                .expectStatus().isEqualTo(409).expectBody().jsonPath("$.code").isEqualTo("STORY_NOT_TAKEDOWNABLE")
            assertThat(open(s.id)).isEqualTo(1)
        }
        assertThat(count("SELECT COUNT(*) FROM admin_audit_logs")).isEqualTo(audits)
        assertThat(stories.findById(targets[0].id).orElseThrow().takenDownAt).isNull()
    }

    @Test fun `삭제된 스토리는 STORY_DELETED와 NO_VIOLATION을 허용하고 삭제되지 않은 스토리의 STORY_DELETED는 409이다`() {
        val deleted = story(deletedAt = base)
        report(deleted, base)
        report(deleted, base.plusSeconds(10))
        assertThat(json(resolve(deleted.publicId, body("STORY_DELETED", base)).expectStatus().isOk)["resolvedCount"].asInt()).isEqualTo(1)
        assertThat(json(resolve(deleted.publicId, body("NO_VIOLATION", base.plusSeconds(10))).expectStatus().isOk)["resolvedCount"].asInt()).isEqualTo(1)
        val live = story()
        report(live, base)
        resolve(live.publicId, body("STORY_DELETED", base)).expectStatus().isEqualTo(409)
            .expectBody().jsonPath("$.code").isEqualTo("STORY_NOT_DELETED")
        assertThat(open(live.id)).isEqualTo(1)
    }

    @Test fun `잘못된 처리 요청은 400이고 아무것도 바꾸지 않는다`() {
        val s = story()
        report(s, base)
        val invalid = listOf(
            mapOf("reportedUntil" to base.toString(), "reason" to "메모"),
            body("BOGUS", base),
            body("NO_VIOLATION", null),
            body("NO_VIOLATION", "어제"),
            body("NO_VIOLATION", base, mapOf("reason" to "   ")),
            body("NO_VIOLATION", base, mapOf("reason" to "가".repeat(501))),
            body("NO_VIOLATION", base, mapOf("reason" to null)),
            body("TAKEN_DOWN", base),
            body("NO_VIOLATION", base, mapOf("takedownReasonCode" to "SEXUAL_CONTENT")),
            body("TAKEN_DOWN", base, mapOf("takedownReasonCode" to "ETC")),
            body("TAKEN_DOWN", base, mapOf("takedownReasonCode" to "ETC", "takedownReasonDetail" to "가".repeat(101))),
            body("TAKEN_DOWN", base, mapOf("takedownReasonCode" to "SEXUAL_CONTENT", "takedownReasonDetail" to "사유")),
        )
        for (request in invalid) resolve(s.publicId, request).expectStatus().isBadRequest
        resolve("not-a-uuid", body("NO_VIOLATION", base)).expectStatus().isBadRequest
        resolve(UUID.randomUUID(), body("NO_VIOLATION", base)).expectStatus().isNotFound
        assertThat(open(s.id)).isEqualTo(1)
        assertThat(count("SELECT COUNT(*) FROM admin_audit_logs")).isZero()
    }

    @Test fun `공개 중단 API는 그 스토리의 미처리 신고를 모두 TAKEN_DOWN으로 종결하고 처리된 신고는 그대로 둔다`() {
        val s = story()
        report(s, base)
        report(s, base.plusSeconds(10))
        report(s, base.plusSeconds(20))
        jdbc.update("UPDATE story_reports SET resolved_at = CURRENT_TIMESTAMP, resolution = 'NO_VIOLATION', resolved_by_user_id = ? WHERE created_at = ?",
            admin.id, Timestamp.from(base.plusSeconds(20)))
        val response = json(client.post().uri("/api/v1/admin/moderation/stories/${s.publicId}/takedown").header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json").body("""{"reasonCode":"COPYRIGHT_INFRINGEMENT"}""").exchange().expectStatus().isOk)
        assertThat(response.has("resolvedReportCount")).isFalse()
        val rows = jdbc.queryForList("SELECT resolution, resolved_by_user_id, resolved_at FROM story_reports ORDER BY created_at")
        assertThat(rows.map { it["resolution"] }).containsExactly("TAKEN_DOWN", "TAKEN_DOWN", "NO_VIOLATION")
        assertThat(rows.take(2).map { (it["resolved_by_user_id"] as Number).toLong() }).containsOnly(admin.id)
        val takenDownAt = Instant.parse(response["takenDownAt"].asText())
        assertThat(rows.take(2).map { (it["resolved_at"] as java.time.OffsetDateTime).toInstant() })
            .allSatisfy { assertThat(it).isCloseTo(takenDownAt, org.assertj.core.api.Assertions.within(1, ChronoUnit.MICROS)) }
        assertThat(jdbc.queryForObject("SELECT after_state FROM admin_audit_logs", String::class.java)).contains("\"resolvedReportCount\":2")
        assertThat(jdbc.queryForList("SELECT action FROM admin_audit_logs", String::class.java)).containsExactly("STORY_TAKEN_DOWN")
    }
}
