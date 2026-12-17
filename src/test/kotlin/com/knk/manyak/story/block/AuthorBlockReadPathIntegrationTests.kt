package com.knk.manyak.story.block

import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.image.service.ImageModerationStatus
import com.knk.manyak.search.dto.StorySearchDocument
import com.knk.manyak.search.service.StorySearchIndexer
import com.knk.manyak.story.dto.StoryStatus
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.home.HomeSection
import com.knk.manyak.story.home.HomeSectionRepository
import com.knk.manyak.story.home.HomeSectionSource
import com.knk.manyak.story.home.HomeSectionStory
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.story.service.StoryExploreSeedSource
import com.knk.manyak.story.service.StoryListSort
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import com.knk.manyak.support.MockedBoundaryIntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.opensearch.client.opensearch.OpenSearchClient
import org.opensearch.client.opensearch._types.FieldValue
import org.opensearch.client.opensearch.core.SearchRequest
import org.opensearch.client.opensearch.core.SearchResponse
import org.opensearch.client.opensearch.core.search.Hit
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.time.Instant
import java.util.UUID
import com.knk.manyak.support.reviewPendingShares

/**
 * STORY 5-5-10 차단의 조회 적용(KNK-2477). 회원 A(me)가 작성자 B(blocked)를 차단했을 때 공개 목록, 탐색, 홈, 검색에서 B의 스토리가 빠지고
 * 상세와 채팅 시작은 404 `AUTHOR_BLOCKED`이며 나머지 경로는 그대로인지 본다. 차단과 해제는 실제 API로 만든다.
 */
class AuthorBlockReadPathIntegrationTests : MockedBoundaryIntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var shareReviewer: com.knk.manyak.chat.share.ChatShareReviewer
    @Autowired private lateinit var shareReviewStore: com.knk.manyak.chat.share.ChatShareReviewStore
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var stories: StoryRepository
    @Autowired private lateinit var sections: HomeSectionRepository
    @Autowired private lateinit var tokens: JwtTokenProvider
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var seeds: StoryExploreSeedSource
    @Autowired private lateinit var openSearch: OpenSearchClient
    @Autowired private lateinit var indexer: StorySearchIndexer

    private val json = JsonMapper()
    private lateinit var me: User
    private lateinit var blocked: User
    private lateinit var other: User
    /** 스토리도 차단도 없는 회원. 탐색은 요청자 소유를 빼므로 작성자가 아닌 회원으로 "차단하지 않은 회원"을 본다. */
    private lateinit var bystander: User
    private lateinit var official: User
    private lateinit var blockedStories: List<Story>
    private lateinit var otherStories: List<Story>
    private var clock = Instant.parse("2026-12-01T00:00:00Z")

    @BeforeEach fun setUp() {
        cleaner.cleanAll()
        `when`(seeds.nextSeed()).thenReturn(42L)
        me = member("차단하는 회원")
        blocked = member("차단될 작가")
        other = member("다른 작가")
        bystander = member("구경하는 회원")
        official = users.save(User(publicId = UUID.fromString(IntegrationTest.OFFICIAL_USER_PUBLIC_ID), nickname = "마냑"))
        // 최신순으로 B, C가 섞여 있어 limit 2 페이지의 끝자리마다 B가 걸린다.
        val owners = listOf(other, blocked, other, blocked, other, other, blocked, official, other, official)
        val saved = owners.mapIndexed { index, owner -> story(owner, "왕국 이야기 $index") }
        blockedStories = saved.filter { it.userId == blocked.id }
        otherStories = saved.filter { it.userId != blocked.id }
    }

    private fun member(nickname: String) = users.save(User(nickname = nickname))

    private fun story(owner: User?, title: String, visibility: StoryVisibility = StoryVisibility.PUBLIC, deletedAt: Instant? = null): Story {
        clock = clock.plusSeconds(60)
        return stories.save(Story(
            userId = owner?.id, title = title, oneLineIntro = "$title 소개", genre = "판타지",
            visibility = visibility, status = StoryStatus.PUBLISHED, createdAt = clock, deletedAt = deletedAt,
            thumbnailImageUrl = "https://example.com/$title.webp",
        ).apply { thumbnailModerationStatus = ImageModerationStatus.APPROVED })
    }

    private fun bearer(user: User) = "Bearer ${tokens.issueAccessToken(user.publicId)}"

    private fun get(path: String, auth: String? = null): RestTestClient.ResponseSpec =
        client.get().uri(path).let { if (auth == null) it else it.header("Authorization", auth) }.exchange()

    private fun body(spec: RestTestClient.ResponseSpec): JsonNode =
        json.readTree(spec.expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody!!)

    private fun blockAuthor(story: Story = blockedStories.first()) =
        client.post().uri("/api/v1/stories/${story.publicId}/author-block").header("Authorization", bearer(me)).exchange().expectStatus().isOk

    private fun unblockAuthor(story: Story = blockedStories.first()) =
        client.delete().uri("/api/v1/stories/${story.publicId}/author-block").header("Authorization", bearer(me)).exchange().expectStatus().isNoContent

    private fun ids(page: JsonNode): List<String> = page["items"].let { items -> (0 until items.size()).map { items[it]["id"].asString() } }

    /** 커서를 따라 끝까지 읽어 페이지별 식별자를 돌려준다. */
    private fun pages(path: String, auth: String?): List<List<String>> {
        val result = mutableListOf<List<String>>()
        var cursor: String? = null
        do {
            val separator = if (path.contains('?')) '&' else '?'
            val page = body(get(path + (cursor?.let { "${separator}cursor=$it" } ?: ""), auth))
            result += ids(page)
            cursor = page["nextCursor"].takeUnless { it == null || it.isNull }?.asString()
            check(result.size < 50) { "커서가 끝나지 않습니다." }
        } while (cursor != null)
        return result
    }

    private val blockedIds get() = blockedStories.map { it.publicId.toString() }.toSet()

    private fun assertBlockedRemoved(path: String) {
        val anonymous = pages(path, null)
        val before = pages(path, bearer(me))
        assertThat(before).isEqualTo(anonymous)
        assertThat(anonymous.flatten()).containsAnyElementsOf(blockedIds)

        blockAuthor()
        val after = pages(path, bearer(me))
        assertThat(after.flatten()).doesNotContainAnyElementsOf(blockedIds)
        assertThat(after.flatten()).isEqualTo(anonymous.flatten().filterNot { it in blockedIds })
        assertThat(after.flatten()).doesNotHaveDuplicates()
        // 마지막 페이지만 limit보다 짧다. 차단된 항목이 페이지 끝에 있어도 커서가 다음 항목을 건너뛰지 않는다.
        assertThat(after.dropLast(1)).allSatisfy { assertThat(it).hasSize(2) }
        assertThat(pages(path, null)).isEqualTo(anonymous)
        assertThat(pages(path, bearer(bystander))).isEqualTo(anonymous)
        assertThat(pages(path, "Bearer forged.token.value")).isEqualTo(anonymous)

        unblockAuthor()
        assertThat(pages(path, bearer(me))).isEqualTo(anonymous)
    }

    @Test fun `공개 목록은 정렬 네 가지 모두 차단한 작성자를 빼고 페이지 크기와 커서를 유지한다`() {
        for (sort in listOf("popular", "latest", "likes", "chats")) assertBlockedRemoved("/api/v1/stories?sort=$sort&limit=2")
    }

    @Test fun `오리지널 필터는 차단이 있어도 그대로 끝까지 읽힌다`() {
        blockAuthor()
        val anonymous = pages("/api/v1/stories?filter=original&sort=latest&limit=1", null)
        assertThat(anonymous.flatten()).hasSize(2)
        assertThat(pages("/api/v1/stories?filter=original&sort=latest&limit=1", bearer(me))).isEqualTo(anonymous)
    }

    @Test fun `차단한 작성자의 스토리만 있으면 빈 페이지와 null 커서다`() {
        otherStories.forEach { stories.save(it.apply { deletedAt = Instant.now() }) }
        blockAuthor()
        val page = body(get("/api/v1/stories?sort=latest&limit=2", bearer(me)))
        assertThat(page["items"].size()).isZero()
        assertThat(page["nextCursor"].isNull).isTrue()
        assertThat(body(get("/api/v1/stories/explore?limit=2", bearer(me)))["items"].size()).isZero()
    }

    @Test fun `탐색은 같은 시드로 끝까지 차단한 작성자를 뺀다`() {
        assertBlockedRemoved("/api/v1/stories/explore?limit=2")
    }

    @Test fun `만료 토큰과 토큰 없음은 목록과 탐색과 검색과 홈에서 차단 없이 200이다`() {
        blockAuthor()
        val expired = "Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.invalid"
        // 검색은 OpenSearch 장애로 대체 검색(DB)을 타게 해 색인 없이도 차단 조건이 걸리는 쿼리를 지나게 한다.
        doThrow(IOException("unavailable")).`when`(openSearch).search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java))
        for (path in listOf("/api/v1/stories", "/api/v1/stories/explore", "/api/v1/stories/search?q=왕국&limit=50", "/api/v1/stories/home")) {
            for (auth in listOf(null, expired, "Basic abc")) {
                assertThat(body(get(path, auth)).toString()).contains(blockedStories.first().publicId.toString())
            }
        }
    }

    private fun homeIds(auth: String?): List<List<String>> = body(get("/api/v1/stories/home", auth))["sections"].let { sections ->
        (0 until sections.size()).map { ids(sections[it]) }
    }

    @Test fun `홈의 기본 섹션은 상한까지 차단한 작성자 외 스토리를 채운다`() {
        val anonymous = homeIds(null)
        assertThat(anonymous.first()).containsAnyElementsOf(blockedIds)
        assertThat(homeIds(bearer(me))).isEqualTo(anonymous)

        blockAuthor()
        val after = homeIds(bearer(me))
        assertThat(after.first()).isEqualTo(anonymous.first().filterNot { it in blockedIds })
        assertThat(after[1]).isEqualTo(anonymous[1])
        assertThat(homeIds(null)).isEqualTo(anonymous)
        assertThat(homeIds(bearer(bystander))).isEqualTo(anonymous)

        unblockAuthor()
        assertThat(homeIds(bearer(me))).isEqualTo(anonymous)
    }

    @Test fun `홈의 필터 섹션은 상한을 채우고 수동 지정 섹션은 차단한 작성자를 건너뛰고 뒤 스토리를 당긴다`() {
        val manualOrder = listOf(blockedStories[0], otherStories[0], blockedStories[1], otherStories[1], otherStories[2])
        sections.save(HomeSection(name = "수동", source = HomeSectionSource.MANUAL, itemLimit = 2, sortOrder = 1,
            stories = manualOrder.mapIndexed { index, story -> HomeSectionStory(story.id, index + 1) }.toMutableSet()))
        sections.save(HomeSection(name = "필터", source = HomeSectionSource.FILTER, sortBy = StoryListSort.LATEST, itemLimit = 3, sortOrder = 2))
        val anonymous = homeIds(null)
        assertThat(anonymous[0]).containsExactly(blockedStories[0].publicId.toString(), otherStories[0].publicId.toString())

        blockAuthor()
        val after = homeIds(bearer(me))
        assertThat(after[0]).containsExactly(otherStories[0].publicId.toString(), otherStories[1].publicId.toString())
        val latestOthers = otherStories.sortedByDescending { it.createdAt }.take(3).map { it.publicId.toString() }
        assertThat(after[1]).isEqualTo(latestOthers)
        assertThat(homeIds(null)).isEqualTo(anonymous)
    }

    private fun hit(story: Story, score: Double): Hit<StorySearchDocument> = Hit.Builder<StorySearchDocument>()
        .index("stories-dev").id(story.publicId.toString())
        .source(StorySearchDocument(publicId = story.publicId.toString(), title = story.title, visible = true))
        .sort(listOf(FieldValue.of(score), FieldValue.of(story.createdAt.toEpochMilli()), FieldValue.of(story.publicId.toString())))
        .build()

    private fun searchResponse(hits: List<Hit<StorySearchDocument>>): SearchResponse<StorySearchDocument> =
        SearchResponse.Builder<StorySearchDocument>().took(1).timedOut(false)
            .shards { it.total(1).successful(1).failed(0) }.hits { it.hits(hits) }.build()

    @Test fun `검색은 DB 재검사에서 차단한 작성자를 빼고 재색인하지 않으며 다음 커서는 남는다`() {
        val hits = blockedStories.mapIndexed { index, story -> hit(story, 10.0 - index) } + hit(otherStories[0], 1.0)
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java))).thenReturn(searchResponse(hits))
        val anonymous = body(get("/api/v1/stories/search?q=왕국&limit=3"))
        assertThat(ids(anonymous)).containsExactlyElementsOf(blockedStories.map { it.publicId.toString() })
        assertThat(body(get("/api/v1/stories/search?q=왕국&limit=3", bearer(me)))).isEqualTo(anonymous)

        blockAuthor()
        val after = body(get("/api/v1/stories/search?q=왕국&limit=3", bearer(me)))
        assertThat(after["items"].size()).isZero()
        assertThat(after["nextCursor"].isNull).isFalse()
        verify(indexer, never()).index(anyLong())
        assertThat(body(get("/api/v1/stories/search?q=왕국&limit=3"))).isEqualTo(anonymous)
        assertThat(body(get("/api/v1/stories/search?q=왕국&limit=3", "Bearer forged.token.value"))).isEqualTo(anonymous)

        unblockAuthor()
        assertThat(body(get("/api/v1/stories/search?q=왕국&limit=3", bearer(me)))).isEqualTo(anonymous)
    }

    @Test fun `대체 검색도 쿼리에서 차단한 작성자를 뺀다`() {
        doThrow(IOException("unavailable")).`when`(openSearch).search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java))
        val anonymous = ids(body(get("/api/v1/stories/search?q=왕국&limit=50")))
        assertThat(anonymous).containsAll(blockedIds)

        blockAuthor()
        assertThat(ids(body(get("/api/v1/stories/search?q=왕국&limit=50", bearer(me))))).isEqualTo(anonymous.filterNot { it in blockedIds })
        assertThat(ids(body(get("/api/v1/stories/search?q=왕국&limit=50")))).isEqualTo(anonymous)
    }

    private fun errorCode(spec: RestTestClient.ResponseSpec): String =
        json.readTree(spec.expectStatus().isNotFound.expectBody(String::class.java).returnResult().responseBody!!)["code"].asString()

    @Test fun `상세는 차단한 작성자의 공개 스토리만 AUTHOR_BLOCKED이고 읽을 수 없는 스토리는 NOT_FOUND다`() {
        val target = blockedStories.first()
        get("/api/v1/stories/${target.publicId}", bearer(me)).expectStatus().isOk
        val hidden = story(blocked, "비공개", visibility = StoryVisibility.PRIVATE)
        val deleted = story(blocked, "삭제", deletedAt = Instant.now())

        blockAuthor()
        assertThat(errorCode(get("/api/v1/stories/${target.publicId}", bearer(me)))).isEqualTo("AUTHOR_BLOCKED")
        assertThat(errorCode(get("/api/v1/stories/${hidden.publicId}", bearer(me)))).isEqualTo("NOT_FOUND")
        assertThat(errorCode(get("/api/v1/stories/${deleted.publicId}", bearer(me)))).isEqualTo("NOT_FOUND")
        get("/api/v1/stories/${target.publicId}").expectStatus().isOk
        get("/api/v1/stories/${target.publicId}", bearer(other)).expectStatus().isOk
        get("/api/v1/stories/${target.publicId}", bearer(blocked)).expectStatus().isOk
        get("/api/v1/stories/${hidden.publicId}", bearer(blocked)).expectStatus().isOk
        get("/api/v1/stories/${otherStories.first().publicId}", bearer(me)).expectStatus().isOk

        unblockAuthor()
        get("/api/v1/stories/${target.publicId}", bearer(me)).expectStatus().isOk
    }

    private fun startChat(story: Story, user: User?) = client.post().uri("/api/v1/chats")
        .let { if (user == null) it else it.header("Authorization", bearer(user)) }
        .contentType(MediaType.APPLICATION_JSON).body(mapOf("storyId" to story.publicId.toString())).exchange()

    @Test fun `채팅 시작은 차단한 작성자의 스토리면 AUTHOR_BLOCKED이고 해제하면 다시 된다`() {
        val target = blockedStories.first()
        blockAuthor()
        assertThat(errorCode(startChat(target, me))).isEqualTo("AUTHOR_BLOCKED")
        startChat(target, other).expectStatus().isCreated
        startChat(target, null).expectStatus().isCreated
        startChat(target, blocked).expectStatus().isCreated
        unblockAuthor()
        startChat(target, me).expectStatus().isCreated
    }

    @Test fun `일괄 조회와 좋아요와 신고와 기존 채팅과 공유 링크는 차단 전과 같다`() {
        val target = blockedStories.first()
        val chat = json.readTree(startChat(target, me).expectStatus().isCreated.expectBody(String::class.java).returnResult().responseBody!!)["id"].asString()
        val share = json.readTree(client.post().uri("/api/v1/chats/$chat/shares").header("Authorization", bearer(me)).exchange()
            .expectStatus().isCreated.expectBody(String::class.java).returnResult().responseBody!!)["shareId"].asString()
        shareReviewer.reviewPendingShares(shareReviewStore)
        fun batch() = body(client.post().uri("/api/v1/stories/batch").header("Authorization", bearer(me))
            .contentType(MediaType.APPLICATION_JSON).body(mapOf("storyIds" to listOf(target.publicId.toString()))).exchange())
        val beforeBatch = batch()
        val beforeChat = body(get("/api/v1/chats/$chat", bearer(me)))
        val beforeMine = body(get("/api/v1/users/me/chats", bearer(me)))
        val beforeShare = body(get("/api/v1/shares/$share"))

        blockAuthor()
        assertThat(batch()).isEqualTo(beforeBatch)
        assertThat(body(get("/api/v1/chats/$chat", bearer(me)))).isEqualTo(beforeChat)
        assertThat(body(get("/api/v1/users/me/chats", bearer(me)))).isEqualTo(beforeMine)
        assertThat(body(get("/api/v1/shares/$share"))).isEqualTo(beforeShare)
        client.post().uri("/api/v1/stories/${target.publicId}/like").header("Authorization", bearer(me)).exchange().expectStatus().isNoContent
        client.post().uri("/api/v1/stories/${target.publicId}/reports").header("Authorization", bearer(me))
            .contentType(MediaType.APPLICATION_JSON).body(mapOf("reason" to "SPAM")).exchange().expectStatus().isCreated
    }
}
