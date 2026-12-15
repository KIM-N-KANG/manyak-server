package com.knk.manyak.story.block

import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.global.observability.StructuredLogger
import com.knk.manyak.story.dto.StoryStatus
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import com.knk.manyak.support.SlackCapture
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** MODERATION 5-5-13, 5-5-14 작성자 차단, 해제, 내 차단 목록(KNK-2476). H2라 FK와 체크 제약은 PostgreSQL 시험이 본다. */
class AuthorBlockIntegrationTests : IntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var stories: StoryRepository
    @Autowired private lateinit var blocks: UserBlockRepository
    @Autowired private lateinit var tokens: JwtTokenProvider
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var slack: SlackCapture
    @Autowired private lateinit var structuredLogger: StructuredLogger
    @Autowired private lateinit var meters: MeterRegistry

    private val json = JsonMapper()
    private lateinit var me: User
    private lateinit var author: User
    private lateinit var story: Story

    @BeforeEach fun setUp() {
        cleaner.cleanAll()
        slack.reset()
        me = member("차단하는 회원")
        author = member("은빛여우", profile = "https://cdn.test/profile-presets/fox.webp")
        story = publicStory(author, "차단 기준이 되는 스물한 글자 넘는 스토리 제목")
    }

    @AfterEach fun tearDown() = slack.reset()

    private fun member(nickname: String, status: UserStatus = UserStatus.ACTIVE, profile: String? = null, publicId: UUID = UUID.randomUUID()) =
        users.save(User(publicId = publicId, nickname = nickname, status = status, profileImageUrl = profile))

    private fun publicStory(owner: User?, title: String = "공개 스토리", visibility: StoryVisibility = StoryVisibility.PUBLIC) =
        stories.save(Story(userId = owner?.id, title = title, visibility = visibility, status = StoryStatus.PUBLISHED))

    private fun bearer(user: User) = "Bearer ${tokens.issueAccessToken(user.publicId)}"

    private fun block(storyId: Any, user: User = me) =
        client.post().uri("/api/v1/stories/$storyId/author-block").header("Authorization", bearer(user)).exchange()

    private fun blockOk(storyId: Any = story.publicId, user: User = me): JsonNode =
        json.readTree(block(storyId, user).expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody!!)

    private fun unblockByStory(storyId: Any, user: User = me) =
        client.delete().uri("/api/v1/stories/$storyId/author-block").header("Authorization", bearer(user)).exchange()

    private fun unblockById(blockId: Any, user: User = me) =
        client.delete().uri("/api/v1/users/me/blocks/$blockId").header("Authorization", bearer(user)).exchange()

    private fun list(query: String = "", user: User = me) =
        client.get().uri("/api/v1/users/me/blocks$query").header("Authorization", bearer(user)).exchange()

    private fun listOk(query: String = "", user: User = me): JsonNode =
        json.readTree(list(query, user).expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody!!)

    private fun errorCode(spec: RestTestClient.ResponseSpec, status: Int): String {
        spec.expectStatus().isEqualTo(status)
        return json.readTree(spec.expectBody(String::class.java).returnResult().responseBody!!)["code"].asString()
    }

    private fun counted(outcome: String) =
        meters.find(AuthorBlockService.METRIC).tag("outcome", outcome).counter()?.count() ?: 0.0

    private fun rows() = blocks.findAll()

    private fun ids(body: JsonNode) = body["items"].let { items -> (0 until items.size()).map { items[it]["blockId"].asString() } }

    @Test fun `토큰이 없으면 네 경로 모두 401이다`() {
        client.post().uri("/api/v1/stories/${story.publicId}/author-block").exchange().expectStatus().isUnauthorized
        client.delete().uri("/api/v1/stories/${story.publicId}/author-block").exchange().expectStatus().isUnauthorized
        client.get().uri("/api/v1/users/me/blocks").exchange().expectStatus().isUnauthorized
        client.delete().uri("/api/v1/users/me/blocks/${UUID.randomUUID()}").exchange().expectStatus().isUnauthorized
        client.post().uri("/api/v1/stories/${story.publicId}/author-block").header("Authorization", "Bearer forged.token.value")
            .exchange().expectStatus().isUnauthorized
        assertThat(rows()).isEmpty()
    }

    @Test fun `차단은 작성자 닉네임과 프로필 이미지와 차단 시각만 돌려주고 한 행과 기준 스토리를 저장하고 커밋 뒤 Slack을 한 번 보낸다`() {
        val before = counted("created")
        val body = blockOk()

        assertThat(body.propertyNames().asSequence().toSet()).containsExactlyInAnyOrder("blockId", "nickname", "profileImageUrl", "blockedAt")
        assertThat(body["nickname"].asString()).isEqualTo("은빛여우")
        assertThat(body["profileImageUrl"].asString()).isEqualTo("https://cdn.test/profile-presets/fox.webp")
        assertThat(body.toString()).doesNotContain(author.publicId.toString()).doesNotContain(me.publicId.toString())
        val row = rows().single()
        assertThat(row.publicId.toString()).isEqualTo(body["blockId"].asString())
        assertThat(Instant.parse(body["blockedAt"].asString())).isEqualTo(row.createdAt)
        assertThat(row.blockerUserId).isEqualTo(me.id)
        assertThat(row.blockedUserId).isEqualTo(author.id)
        assertThat(row.storyId).isEqualTo(story.id)

        val text = slack.await("report").single()
        assertThat(text).isEqualTo(
            "*작성자 차단 \"차단 기준이 되는 스물한 글자 넘는 …\"*\n<https://admin.test/stories/${story.publicId}|관리자에서 보기>",
        )
        assertThat(text).doesNotContain("차단하는 회원").doesNotContain("은빛여우")
        verify(structuredLogger).event("author_blocked", mapOf("block_public_id" to row.publicId.toString(), "story_public_id" to story.publicId.toString()))
        assertThat(counted("created")).isEqualTo(before + 1)
    }

    @Test fun `같은 작성자를 다른 스토리로 다시 차단하면 처음 항목으로 200이고 행과 Slack과 기준 스토리가 바뀌지 않는다`() {
        val first = blockOk()
        slack.await("report")
        val other = publicStory(author, "같은 작가의 다른 스토리")
        val before = counted("existing")

        val second = blockOk(other.publicId)
        val again = blockOk()

        assertThat(second).isEqualTo(first)
        assertThat(again).isEqualTo(first)
        assertThat(rows().single().storyId).isEqualTo(story.id)
        assertThat(slack.quietly("report")).hasSize(1)
        assertThat(counted("existing")).isEqualTo(before + 2)
    }

    @Test fun `본인 스토리는 CANNOT_BLOCK_SELF로 400이다`() {
        val mine = publicStory(me)
        assertThat(errorCode(block(mine.publicId), 400)).isEqualTo("CANNOT_BLOCK_SELF")
        assertThat(rows()).isEmpty()
    }

    @Test fun `게스트 소유와 공식 계정과 탈퇴 작성자의 스토리는 AUTHOR_NOT_BLOCKABLE로 400이다`() {
        val official = member("마냑", publicId = UUID.fromString(OFFICIAL_USER_PUBLIC_ID))
        val withdrawn = member("탈퇴한 회원", status = UserStatus.DELETED)
        val before = counted("not_blockable")
        for (target in listOf(publicStory(null), publicStory(official), publicStory(withdrawn))) {
            assertThat(errorCode(block(target.publicId), 400)).isEqualTo("AUTHOR_NOT_BLOCKABLE")
        }
        assertThat(rows()).isEmpty()
        assertThat(slack.quietly("report")).isEmpty()
        assertThat(counted("not_blockable")).isEqualTo(before + 3)
    }

    @Test fun `없거나 삭제됐거나 읽을 수 없거나 UUID가 아닌 스토리는 404다`() {
        val deleted = publicStory(author).also { it.deletedAt = Instant.now(); stories.save(it) }
        val hidden = publicStory(author, visibility = StoryVisibility.PRIVATE)
        for (target in listOf(UUID.randomUUID(), deleted.publicId, hidden.publicId, "not-a-uuid")) {
            block(target).expectStatus().isNotFound
        }
        assertThat(rows()).isEmpty()
    }

    @Test fun `정지 회원도 차단과 목록과 해제를 할 수 있고 같은 회원의 신고는 403이다`() {
        val suspended = member("정지 회원", status = UserStatus.SUSPENDED)
        val blockId = blockOk(user = suspended)["blockId"].asString()
        assertThat(slack.await("report")).hasSize(1)
        assertThat(listOk(user = suspended)["items"].single()["blockId"].asString()).isEqualTo(blockId)
        unblockById(blockId, suspended).expectStatus().isNoContent
        assertThat(rows()).isEmpty()

        client.post().uri("/api/v1/stories/${story.publicId}/reports").header("Authorization", bearer(suspended))
            .contentType(MediaType.APPLICATION_JSON).body("""{"reason":"SPAM"}""").exchange().expectStatus().isForbidden
    }

    @Test fun `탈퇴 회원의 토큰은 차단할 수 없다`() {
        val gone = member("탈퇴 회원", status = UserStatus.DELETED)
        block(story.publicId, gone).expectStatus().isUnauthorized
        assertThat(rows()).isEmpty()
    }

    @Test fun `Slack 전송이 실패해도 차단은 200이고 행이 남는다`() {
        slack.failure = RuntimeException("slack down")
        blockOk()
        slack.await("report")
        assertThat(rows()).hasSize(1)
    }

    @Test fun `차단당한 작성자의 내 스토리 목록과 스토리 상세는 차단 전과 같다`() {
        fun mine() = client.get().uri("/api/v1/users/me/stories").header("Authorization", bearer(author)).exchange()
            .expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody
        fun detail() = client.get().uri("/api/v1/stories/${story.publicId}").header("Authorization", bearer(author)).exchange()
            .expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody
        val before = mine() to detail()
        blockOk()
        assertThat(mine() to detail()).isEqualTo(before)
    }

    @Test fun `스토리 기준 해제는 내 행만 지우고 차단이 없거나 차단할 수 없는 작성자여도 204다`() {
        val other = member("다른 회원")
        val mine = blockOk()["blockId"].asString()
        val theirs = blockOk(user = other)["blockId"].asString()

        unblockByStory(story.publicId).expectStatus().isNoContent
        assertThat(rows().map { it.publicId.toString() }).containsExactly(theirs)
        verify(structuredLogger).event("author_unblocked", mapOf("block_public_id" to mine, "by" to "STORY"))

        unblockByStory(story.publicId).expectStatus().isNoContent
        unblockByStory(publicStory(null).publicId).expectStatus().isNoContent
        unblockByStory(publicStory(me).publicId).expectStatus().isNoContent
        assertThat(rows()).hasSize(1)
    }

    @Test fun `스토리 기준 해제는 공개 범위를 보지 않는다`() {
        blockOk()
        story.visibility = StoryVisibility.PRIVATE
        stories.save(story)
        unblockByStory(story.publicId).expectStatus().isNoContent
        assertThat(rows()).isEmpty()
    }

    @Test fun `스토리 기준 해제의 대상 스토리가 없거나 삭제됐거나 UUID가 아니면 404다`() {
        blockOk()
        story.deletedAt = Instant.now()
        stories.save(story)
        for (target in listOf(UUID.randomUUID(), story.publicId, "not-a-uuid")) unblockByStory(target).expectStatus().isNotFound
        // 기준 스토리가 지워져도 차단과 목록 항목은 남고 목록 항목으로 해제한다.
        val item = listOk()["items"].single()
        assertThat(item["nickname"].asString()).isEqualTo("은빛여우")
        unblockById(item["blockId"].asString()).expectStatus().isNoContent
        assertThat(rows()).isEmpty()
    }

    @Test fun `목록 항목 해제는 반복해도 204이고 다른 회원의 항목은 지우지 않으며 UUID가 아니면 404다`() {
        val other = member("다른 회원")
        val mine = blockOk()["blockId"].asString()
        val theirs = blockOk(user = other)["blockId"].asString()

        unblockById(mine).expectStatus().isNoContent
        unblockById(mine).expectStatus().isNoContent
        unblockById(theirs).expectStatus().isNoContent
        unblockById("not-a-uuid").expectStatus().isNotFound

        assertThat(rows().map { it.publicId.toString() }).containsExactly(theirs)
        verify(structuredLogger).event("author_unblocked", mapOf("block_public_id" to mine, "by" to "BLOCK_ID"))
        verify(structuredLogger, never()).event("author_unblocked", mapOf("block_public_id" to theirs, "by" to "BLOCK_ID"))
    }

    @Test fun `차단이 없으면 빈 배열과 null 커서다`() {
        val body = listOk()
        assertThat(body["items"].size()).isZero()
        assertThat(body["nextCursor"].isNull).isTrue()
    }

    @Test fun `목록은 차단 시각 내림차순이고 같으면 blockId 내림차순이며 limit 다음 페이지를 이어 준다`() {
        val at = Instant.now().truncatedTo(ChronoUnit.MICROS)
        val authors = (1..3).map { member("작가$it") }
        val older = blocks.save(UserBlock(blockerUserId = me.id, blockedUserId = authors[0].id, storyId = null, createdAt = at.minusSeconds(60)))
        val tied = (1..2).map { blocks.save(UserBlock(blockerUserId = me.id, blockedUserId = authors[it].id, storyId = null, createdAt = at)) }
        val expected = tied.map { it.publicId.toString() }.sortedDescending() + older.publicId.toString()

        val first = listOk("?limit=2")
        assertThat(first.let(::ids)).isEqualTo(expected.take(2))
        val cursor = first["nextCursor"].asString()
        val second = listOk("?limit=2&cursor=$cursor")
        assertThat(second.let(::ids)).isEqualTo(expected.drop(2))
        assertThat(second["nextCursor"].isNull).isTrue()

        // 첫 페이지의 항목을 해제해도 둘째 페이지는 남은 항목을 빠짐이나 중복 없이 준다.
        unblockById(expected[0]).expectStatus().isNoContent
        assertThat(listOk("?limit=2&cursor=$cursor").let(::ids)).isEqualTo(expected.drop(2))
        // 다른 회원이 내 커서를 보내도 자기 행만 읽는다.
        assertThat(listOk("?limit=2&cursor=$cursor", member("다른 회원"))["items"].size()).isZero()
    }

    @Test fun `limit은 생략 20, 0과 1은 1, 50은 50, 51은 50으로 보정하고 정수가 아니면 400이다`() {
        val authors = (1..51).map { member("작가$it") }
        authors.forEach { blocks.save(UserBlock(blockerUserId = me.id, blockedUserId = it.id, storyId = null)) }
        for ((query, size) in listOf("" to 20, "?limit=0" to 1, "?limit=-3" to 1, "?limit=1" to 1, "?limit=50" to 50, "?limit=51" to 50)) {
            assertThat(listOk(query)["items"].size()).describedAs(query).isEqualTo(size)
        }
        assertThat(errorCode(list("?limit=abc"), 400)).isEqualTo("BAD_REQUEST")
    }

    @Test fun `해석할 수 없는 커서는 400이다`() {
        assertThat(errorCode(list("?cursor=%25%25"), 400)).isEqualTo("BAD_REQUEST")
    }

    @Test fun `목록은 작성자의 현재 닉네임과 이미지를 싣고 이미지가 없으면 null이다`() {
        blockOk()
        author.nickname = "새벽정원"
        author.profileImageUrl = null
        users.save(author)
        val item = listOk()["items"].single()
        assertThat(item["nickname"].asString()).isEqualTo("새벽정원")
        assertThat(item["profileImageUrl"].isNull).isTrue()
        assertThat(item.propertyNames().asSequence().toSet()).containsExactlyInAnyOrder("blockId", "nickname", "profileImageUrl", "blockedAt")
    }

    @Test fun `차단한 회원이 탈퇴하면 그 회원이 한 차단과 받은 차단이 모두 지워지고 다른 회원의 차단은 남는다`() {
        val other = member("다른 회원")
        val third = member("세 번째 회원")
        blockOk()                                        // me -> author
        blockOk(publicStory(me).publicId, other)         // other -> me
        blockOk(user = third)                            // third -> author

        client.delete().uri("/api/v1/users/me").header("Authorization", bearer(me)).exchange().expectStatus().isNoContent

        assertThat(rows().map { it.blockerUserId to it.blockedUserId }).containsExactly(third.id to author.id)
    }

    @Test fun `차단당한 작성자가 탈퇴하면 받은 차단이 지워진다`() {
        blockOk()
        client.delete().uri("/api/v1/users/me").header("Authorization", bearer(author)).exchange().expectStatus().isNoContent
        assertThat(rows()).isEmpty()
        assertThat(listOk()["items"].size()).isZero()
    }

    @Autowired private lateinit var notifier: SlackAuthorBlockNotifier

    @Test fun `커밋 뒤 알림 제출이 실행기에서 거부돼도 차단은 200이고 행이 남는다`() {
        val original = org.springframework.test.util.ReflectionTestUtils.getField(notifier, "executor")
        org.springframework.test.util.ReflectionTestUtils.setField(notifier, "executor",
            java.util.concurrent.Executor { throw org.springframework.core.task.TaskRejectedException("포화") })
        try {
            val before = meters.find(SlackAuthorBlockNotifier.METRIC_REJECTED).counter()?.count() ?: 0.0
            blockOk()
            assertThat(rows()).hasSize(1)
            assertThat(meters.find(SlackAuthorBlockNotifier.METRIC_REJECTED).counter()!!.count()).isEqualTo(before + 1)
            assertThat(slack.quietly("report")).isEmpty()
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(notifier, "executor", original)
        }
    }

    @Test fun `H2에서도 쌍 유니크 위반만 쌍 충돌로 판정하고 공개 식별자 유니크 위반은 아니다`() {
        val first = blocks.saveAndFlush(UserBlock(blockerUserId = me.id, blockedUserId = author.id, storyId = null))
        val pair = runCatching { blocks.saveAndFlush(UserBlock(blockerUserId = me.id, blockedUserId = author.id, storyId = null)) }
            .exceptionOrNull()
        val publicId = runCatching {
            blocks.saveAndFlush(UserBlock(publicId = first.publicId, blockerUserId = author.id, blockedUserId = me.id, storyId = null))
        }.exceptionOrNull()

        assertThat(pair).isInstanceOf(org.springframework.dao.DataIntegrityViolationException::class.java)
        assertThat(publicId).isInstanceOf(org.springframework.dao.DataIntegrityViolationException::class.java)
        assertThat(AuthorBlockService.isPairConflict(pair as RuntimeException)).isTrue()
        assertThat(AuthorBlockService.isPairConflict(publicId as RuntimeException)).isFalse()
    }
}
