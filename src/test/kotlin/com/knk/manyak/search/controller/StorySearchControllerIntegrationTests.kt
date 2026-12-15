package com.knk.manyak.search.controller

import com.knk.manyak.search.dto.StorySearchAuthor
import com.knk.manyak.search.dto.StorySearchCursor
import com.knk.manyak.search.dto.StorySearchDocument
import com.knk.manyak.story.event.StoryIndexRequestedEvent
import com.knk.manyak.search.service.StorySearchDocumentReader
import com.knk.manyak.search.service.StorySearchIndexer
import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.story.dto.*
import com.knk.manyak.story.entity.*
import com.knk.manyak.story.repository.StoryCharacterRepository
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.story.service.GeneralStoryCreationService
import com.knk.manyak.story.service.StoryEditService
import com.knk.manyak.story.service.StoryService
import com.knk.manyak.support.AlternateConfigIntegrationTest
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import com.knk.manyak.support.MockedBoundaryIntegrationTest
import com.knk.manyak.auth.dto.UpdateProfileRequest
import com.knk.manyak.auth.service.UserProfileService
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.*
import org.opensearch.client.opensearch.OpenSearchClient
import org.opensearch.client.opensearch._types.FieldValue
import org.opensearch.client.opensearch.core.SearchRequest
import org.opensearch.client.opensearch.core.SearchResponse
import org.opensearch.client.opensearch.core.search.Hit
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationEventPublisher
import org.springframework.test.web.servlet.client.RestTestClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

class StorySearchControllerIntegrationTests : MockedBoundaryIntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var stories: StoryRepository
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var sessions: com.knk.manyak.story.repository.StoryCreationSessionRepository
    @Autowired private lateinit var storylines: com.knk.manyak.story.repository.StoryCreationStorylineRepository
    @Autowired private lateinit var jwt: com.knk.manyak.auth.jwt.JwtTokenProvider
    @Autowired private lateinit var storyImages: com.knk.manyak.story.service.StoryImageService
    @Autowired private lateinit var characters: StoryCharacterRepository
    @Autowired private lateinit var general: GeneralStoryCreationService
    @Autowired private lateinit var edit: StoryEditService
    @Autowired private lateinit var service: StoryService
    @Autowired private lateinit var profiles: UserProfileService
    @Autowired private lateinit var reader: StorySearchDocumentReader
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var transactions: PlatformTransactionManager
    @Autowired private lateinit var events: ApplicationEventPublisher
    @Autowired private lateinit var openSearch: OpenSearchClient
    @Autowired private lateinit var indexer: StorySearchIndexer

    @BeforeEach
    fun setUp() {
        cleaner.cleanAll()
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java))).thenReturn(response(emptyList()))
    }

    @Test
    fun `검색어 누락과 길이 오류는 상세 조회 404가 아닌 400이다`() {
        client.get().uri("/api/v1/stories/search").exchange().expectStatus().isBadRequest
        for (q in listOf("", "가", "가".repeat(101))) {
            client.get().uri { it.path("/api/v1/stories/search").queryParam("q", q).build() }.exchange().expectStatus().isBadRequest
        }
        verifyNoInteractions(openSearch)
    }

    @Test
    fun `공개 검색은 인증 없이 trim 질의 필터 관련도 정렬과 limit 보정을 적용한다`() {
        for ((limit, size) in listOf(-1 to 2, 100 to 51)) {
            client.get().uri { it.path("/api/v1/stories/search").queryParam("q", " 왕국 ").queryParam("limit", limit).build() }
                .header("Authorization", "Bearer expired-token")
                .exchange().expectStatus().isOk.expectBody().jsonPath("$.items").isEmpty.jsonPath("$.nextCursor").isEmpty
            val request = capturedRequest()
            assertEquals(size, request.size())
            val bool = request.query()!!.bool()
            assertEquals("왕국", bool.should().single { it.isMultiMatch }.multiMatch().query())
            assertEquals(listOf("title^3", "oneLineIntro", "genres", "characterNames"), bool.should().single { it.isMultiMatch }.multiMatch().fields())
            assertEquals("best_fields", bool.should().single { it.isMultiMatch }.multiMatch().type()!!.jsonValue())
            assertEquals("1", bool.minimumShouldMatch())
            val genre = bool.should().single { it.isWildcard }.wildcard()
            assertEquals("genres", genre.field())
            assertEquals("*왕국*", genre.value())
            assertEquals(true, genre.caseInsensitive())
            assertEquals("visible", bool.filter().single().term().field())
            assertTrue(bool.filter().single().term().value().booleanValue())
            assertEquals("desc", request.sort()[0].score().order()!!.jsonValue())
            assertEquals("createdAt", request.sort()[1].field().field())
            assertEquals("desc", request.sort()[1].field().order()!!.jsonValue())
            assertEquals("publicId", request.sort()[2].field().field())
            assertEquals("asc", request.sort()[2].field().order()!!.jsonValue())
            clearInvocations(openSearch)
        }
    }

    @Test
    fun `카드 매핑과 커서 왕복은 마지막 반환 문서의 정렬값을 사용한다`() {
        val document = StorySearchDocument(
            publicId = UUID.randomUUID().toString(), title = "왕국의 마법사", oneLineIntro = "소개", genres = listOf("판타지"),
            thumbnailUrlSm = "https://example.com/small.png", author = StorySearchAuthor(nickname = "작가"),
            turnCount = 12, likeCount = 3, createdAt = 1780000000000, visible = true,
        )
        val owner = users.save(User(nickname = "카드작가", status = UserStatus.ACTIVE))
        stories.save(Story(publicId = UUID.fromString(document.publicId), userId = owner.id, title = document.title))
        val values = listOf(FieldValue.of(3.5), FieldValue.of(document.createdAt), FieldValue.of(document.publicId))
        val hit = Hit.Builder<StorySearchDocument>().index("stories-dev").id(document.publicId).source(document).sort(values).build()
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java))).thenReturn(response(listOf(hit, hit)))
        val body = client.get().uri("/api/v1/stories/search?q=왕국&limit=1").exchange().expectStatus().isOk
            .expectBody(StoryPageResponse::class.java).returnResult().responseBody!!
        assertEquals(document.toSummary(isOriginal = false).copy(author = StoryAuthorResponse(null, owner.nickname, owner.profileImageUrl)), body.items.single())
        assertNotNull(body.nextCursor)
        assertNull(body.items.single().author!!.id)
        assertEquals(Instant.ofEpochMilli(document.createdAt), body.items.single().createdAt)
        clearInvocations(openSearch)
        client.get().uri { it.path("/api/v1/stories/search").queryParam("q", "왕국").queryParam("cursor", body.nextCursor!!).build() }
            .exchange().expectStatus().isOk
        assertEquals(values, capturedRequest().searchAfter())
        client.get().uri { it.path("/api/v1/stories/search").queryParam("q", "마법").queryParam("cursor", body.nextCursor!!).build() }
            .exchange().expectStatus().isBadRequest
        client.get().uri("/api/v1/stories/search?q=왕국&cursor=broken").exchange().expectStatus().isBadRequest
    }

    @Test
    fun `검색 작성자 프로필은 정본에서 배치 조회하고 내부 ID는 숨긴다`() {
        val first = users.save(User(nickname = "첫 작가", profileImageUrl = "https://example.com/first.webp"))
        val second = users.save(User(nickname = "둘째 작가", profileImageUrl = "https://example.com/second.webp"))
        val owners = listOf(first, second, first)
        val hits = owners.mapIndexed { index, owner ->
            val story = stories.save(Story(userId = owner.id, title = "왕국 $index"))
            // 색인 작성자 ID는 정본 소유자와 달라도 무시하며 이미지 정보는 색인에 없다.
            val hit = staleHit(story)
            hit.source()!!.author = StorySearchAuthor(id = Long.MAX_VALUE, nickname = owner.nickname)
            hit
        }
        clearInvocations(users)
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java)))
            .thenReturn(response(hits))

        val body = client.get().uri("/api/v1/stories/search?q=왕국").exchange().expectStatus().isOk
            .expectBody(StoryPageResponse::class.java).returnResult().responseBody!!

        assertEquals(owners.map { it.profileImageUrl }, body.items.map { it.author?.profileImageUrl })
        assertTrue(body.items.all { it.author != null && it.author.id == null })
        verify(users, times(1)).findAllById(argThat { ids ->
            ids.toList().size == 2 && ids.toSet() == setOf(first.id, second.id)
        })
        verify(users, never()).findById(anyLong())
        // 프로필 변경은 재색인 없이 다음 검색부터 반영한다.
        first.profileImageUrl = "https://example.com/updated.webp"
        users.saveAndFlush(first)
        val updated = client.get().uri("/api/v1/stories/search?q=왕국").exchange().expectStatus().isOk
            .expectBody(StoryPageResponse::class.java).returnResult().responseBody!!
        assertEquals(listOf(first.profileImageUrl, second.profileImageUrl, first.profileImageUrl), updated.items.map { it.author?.profileImageUrl })
    }

    @Test
    fun `검색 카드의 오리지널 판정은 색인 작성자 ID 없이도 현재 소유자를 따른다`() {
        val officialId = UUID.fromString(IntegrationTest.OFFICIAL_USER_PUBLIC_ID)
        val official = users.save(User(publicId = officialId, nickname = "마냑"))
        val member = users.save(User(nickname = "일반작가"))
        val original = stories.save(Story(userId = official.id, title = "공식 왕국"))
        val ordinary = stories.save(Story(userId = member.id, title = "회원 왕국"))
        // 현재 색인 생성기는 author.id를 채우지 않는다. 낡은 ID가 남아 있어도 정본 소유자가 기준이다.
        val originalDoc = reader.read(original.id)!!
        assertNull(originalDoc.author!!.id)
        val ordinaryDoc = reader.read(ordinary.id)!!.apply { author!!.id = official.id }
        val hits = listOf(originalDoc, ordinaryDoc).map { document ->
            Hit.Builder<StorySearchDocument>().index("stories-dev").id(document.publicId).source(document).build()
        }
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java)))
            .thenReturn(response(hits))
        clearInvocations(users)

        client.get().uri("/api/v1/stories/search?q=왕국").exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.items.length()").isEqualTo(2)
            .jsonPath("$.items[0].isOriginal").isEqualTo(true)
            .jsonPath("$.items[1].isOriginal").isEqualTo(false)
            .jsonPath("$.items[0].original").doesNotExist()
            .jsonPath("$.items[0].author.id").isEmpty
            .jsonPath("$.items[1].author.id").isEmpty
        verify(users).findByPublicId(officialId)
        verifyNoInteractions(indexer)
    }

    @Test
    fun `공식 회원이 없으면 검색 카드의 isOriginal은 false다`() {
        val member = users.save(User(nickname = "일반작가"))
        val story = stories.save(Story(userId = member.id, title = "회원 왕국"))
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java)))
            .thenReturn(response(listOf(staleHit(story))))
        client.get().uri("/api/v1/stories/search?q=왕국").exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.items[0].isOriginal").isEqualTo(false)
    }

    @Test
    fun `색인에 남은 비공개 스토리는 DB 게이트로 제외하고 즉시 재색인한다`() {
        val user = users.save(User(nickname = "철회작가", status = UserStatus.ACTIVE))
        val visible = stories.save(Story(userId = user.id, title = "공개 왕국"))
        val withdrawn = stories.save(Story(userId = user.id, title = "비공개 왕국", visibility = StoryVisibility.PRIVATE))
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java)))
            .thenReturn(response(listOf(staleHit(visible), staleHit(withdrawn))))
        val body = client.get().uri("/api/v1/stories/search?q=왕국").exchange().expectStatus().isOk
            .expectBody(StoryPageResponse::class.java).returnResult().responseBody!!
        assertEquals(listOf(visible.publicId.toString()), body.items.map { it.id })
        verify(indexer).index(withdrawn.id)
        verify(indexer, never()).index(visible.id)
    }

    @Test
    fun `삭제 초안 게스트 비공개 부재 문서는 숨기고 빈 페이지 커서는 필터 전 hit를 따른다`() {
        val user = users.save(User(nickname = "게이트작가", status = UserStatus.ACTIVE))
        val hidden = listOf(
            Story(userId = user.id, title = "삭제 왕국", deletedAt = Instant.now()),
            Story(userId = user.id, title = "초안 왕국", status = StoryStatus.DRAFT),
            Story(title = "게스트 왕국", visibility = StoryVisibility.PRIVATE),
        ).map(stories::save)
        val missing = Story(title = "없는 왕국")
        val last = staleHit(missing)
        val extra = staleHit(hidden.first())
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java)))
            .thenReturn(response(hidden.map(::staleHit) + last + extra))
        doThrow(IllegalStateException("unavailable")).`when`(indexer).index(hidden.first().id)
        val body = client.get().uri("/api/v1/stories/search?q=왕국&limit=4").exchange().expectStatus().isOk
            .expectBody(StoryPageResponse::class.java).returnResult().responseBody!!
        assertTrue(body.items.isEmpty())
        assertEquals(StorySearchCursor.fromSort(last.sort()).encode("왕국"), body.nextCursor)
        hidden.forEach { verify(indexer).index(it.id) }
        verifyNoMoreInteractions(indexer)
    }

    @Test
    fun `게스트 공개 스토리는 검색에 작성자 없이 노출한다`() {
        val guest = stories.save(Story(title = "게스트 왕국"))
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java)))
            .thenReturn(response(listOf(staleHit(guest))))
        val body = client.get().uri("/api/v1/stories/search?q=왕국").exchange().expectStatus().isOk
            .expectBody(StoryPageResponse::class.java).returnResult().responseBody!!
        assertEquals(guest.publicId.toString(), body.items.single().id)
        assertNull(body.items.single().author)
        verifyNoInteractions(indexer)
    }

    @Test
    fun `게스트 공개 비공개 완성본은 이관 전후 공개만 검색되고 이관 뒤 작성자가 표시된다`() {
        val deviceId = UUID.randomUUID().toString()
        val privateDeviceId = UUID.randomUUID().toString()
        fun completeGuest(visibility: StoryVisibility, ownerDevice: String): Story {
            val session = sessions.save(StoryCreationSession(status = StoryCreationSessionStatus.STORYLINES_GENERATED))
            val storyline = storylines.save(StoryCreationStoryline(creationSession = session, storylineText = "마법 왕국", storylineOrder = 1))
            val result = client.post().uri("/api/v1/stories/simple")
                .header("X-Manyak-Device-Id", ownerDevice)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(mapOf("requestId" to UUID.randomUUID().toString(), "simpleCreationId" to session.id,
                    "storylineId" to storyline.id, "visibility" to visibility.name))
                .exchange().expectStatus().isCreated
                .expectBody(SimpleStoryCreateResponse::class.java).returnResult().responseBody!!
            return stories.findByPublicIdAndDeletedAtIsNull(UUID.fromString(result.id))!!.also {
                assertNull(it.userId)
                assertEquals(visibility, it.visibility)
            }
        }

        val pending = completeGuest(StoryVisibility.PUBLIC, deviceId)
        val private = completeGuest(StoryVisibility.PRIVATE, privateDeviceId)
        // KNK-2478 공개 검수: 승인 전 공개 완성본은 검색 문서에서도 숨는다. 이관 검증을 위해 승인된 상태(표시 해제)로 둔다.
        assertFalse(reader.read(pending.id)!!.visible)
        val public = stories.save(pending.apply { publishReviewStatus = null })
        assertTrue(reader.read(public.id)!!.visible)
        assertNull(reader.read(public.id)!!.author)
        assertFalse(reader.read(private.id)!!.visible)
        // 같은 게스트 시점의 hit를 이관 뒤에도 반환한다. 비공개 hit가 남아도 DB에서 제외해야 한다.
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java)))
            .thenReturn(response(listOf(staleHit(public), staleHit(private))))

        fun search() = client.get().uri("/api/v1/stories/search?q=왕국").exchange().expectStatus().isOk
            .expectBody(StoryPageResponse::class.java).returnResult().responseBody!!.items

        val before = search()
        assertEquals(listOf(public.publicId.toString()), before.map { it.id })
        assertNull(before.single().author)

        val member = users.save(User(nickname = "이관 검색 작가", status = UserStatus.ACTIVE))
        client.post().uri("/api/v1/auth/migrate")
            .header("X-Manyak-Device-Id", deviceId)
            .header("Authorization", "Bearer ${jwt.issueAccessToken(member.publicId)}")
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
            .body(mapOf("storyIds" to listOf(public.publicId.toString())))
            .exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.stories[0].status").isEqualTo("MIGRATED")
        val privateMember = users.save(User(nickname = "비공개 이관 작가", status = UserStatus.ACTIVE))
        client.post().uri("/api/v1/auth/migrate")
            .header("X-Manyak-Device-Id", privateDeviceId)
            .header("Authorization", "Bearer ${jwt.issueAccessToken(privateMember.publicId)}")
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
            .body(mapOf("storyIds" to listOf(private.publicId.toString())))
            .exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.stories[0].status").isEqualTo("MIGRATED")

        val after = search()
        assertEquals(listOf(public.publicId.toString()), after.map { it.id })
        assertEquals(member.nickname, after.single().author!!.nickname)
        assertNull(after.single().author!!.id)
        assertTrue(reader.read(public.id)!!.visible)
        assertEquals(member.nickname, reader.read(public.id)!!.author!!.nickname)
        assertFalse(reader.read(private.id)!!.visible)
        assertEquals(StoryVisibility.PRIVATE, stories.findById(private.id).orElseThrow().visibility)
    }

    private fun staleHit(story: Story): Hit<StorySearchDocument> = Hit.Builder<StorySearchDocument>()
        .index("stories-dev").id(story.publicId.toString())
        .source(StorySearchDocument(publicId = story.publicId.toString(), title = story.title, visible = true))
        .sort(listOf(FieldValue.of(2.0), FieldValue.of(story.createdAt.toEpochMilli()), FieldValue.of(story.publicId.toString())))
        .build()

    @Test
    fun `인덱스가 없으면 빈 목록 대신 DB 대체 검색으로 노출 조건을 만족하는 스토리를 최신순으로 반환한다`() {
        val error = org.opensearch.client.opensearch._types.OpenSearchException(
            org.opensearch.client.opensearch._types.ErrorResponse.Builder().status(404)
                .error { it.type("index_not_found_exception").reason("test") }.build(),
        )
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java))).thenThrow(error)
        val user = users.save(User(nickname = "대체작가", status = UserStatus.ACTIVE))
        val base = Instant.parse("2026-11-01T00:00:00Z")
        val older = stories.save(Story(userId = user.id, title = "오래된 왕국", createdAt = base))
        val newer = stories.save(Story(userId = user.id, title = "새 이야기", oneLineIntro = "작은 왕국의 하루", createdAt = base.plusSeconds(60)))
        val byGenre = stories.save(Story(userId = user.id, title = "장르만", genre = "왕국물", createdAt = base.plusSeconds(30)))
        val guest = stories.save(Story(title = "게스트 왕국", createdAt = base.plusSeconds(10)))
        stories.save(Story(userId = user.id, title = "비공개 왕국", visibility = StoryVisibility.PRIVATE, createdAt = base.plusSeconds(90)))
        stories.save(Story(userId = user.id, title = "초안 왕국", status = StoryStatus.DRAFT, visibility = StoryVisibility.PRIVATE, createdAt = base.plusSeconds(91)))
        stories.save(Story(userId = user.id, title = "삭제 왕국", createdAt = base.plusSeconds(92)).apply { deletedAt = base })
        stories.save(Story(userId = user.id, title = "무관한 제목", createdAt = base.plusSeconds(93)))
        client.get().uri("/api/v1/stories/search?q=왕국&limit=3").exchange().expectStatus().isOk
            .expectBody()
            .jsonPath("$.items[*].id").isEqualTo(listOf(newer, byGenre, guest).map { it.publicId.toString() })
            .jsonPath("$.items[0].author.nickname").isEqualTo("대체작가")
            .jsonPath("$.items[2].author").isEmpty
            .jsonPath("$.nextCursor").isEmpty
        client.get().uri("/api/v1/stories/search?q=왕국").exchange().expectStatus().isOk
            .expectBody().jsonPath("$.items.length()").isEqualTo(4)
            .jsonPath("$.items[3].id").isEqualTo(older.publicId.toString())
    }

    @Test
    fun `저장소 장애 중 커서 없는 요청은 대체 검색이고 커서 있는 요청은 503이다`() {
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java))).thenThrow(java.io.IOException("unavailable"))
        val user = users.save(User(nickname = "장애작가", status = UserStatus.ACTIVE))
        val story = stories.save(Story(userId = user.id, title = "100% 진짜_왕국"))
        stories.save(Story(userId = user.id, title = "1000 진짜X왕국"))
        val latin = stories.save(Story(userId = user.id, title = "BL Kingdom"))
        fun search(q: String) = client.get().uri { it.path("/api/v1/stories/search").queryParam("q", q).build() }.exchange()
        // %와 _는 와일드카드가 아니라 문자 그대로 비교한다. 대소문자는 구분하지 않는다.
        search("0% 진짜_").expectStatus().isOk
            .expectBody().jsonPath("$.items[*].id").isEqualTo(listOf(story.publicId.toString())).jsonPath("$.nextCursor").isEmpty
        search("bl kINGDOM").expectStatus().isOk
            .expectBody().jsonPath("$.items[*].id").isEqualTo(listOf(latin.publicId.toString()))
        val cursor = StorySearchCursor.fromSort(listOf(FieldValue.of(1.0), FieldValue.of(1L), FieldValue.of(UUID.randomUUID().toString()))).encode("왕국")
        client.get().uri("/api/v1/stories/search?q=왕국&cursor=$cursor").exchange().expectStatus().isEqualTo(503)
    }

    @Test
    fun `저장소 장애 중 커서 요청의 503은 Sentry에 보내지 않고 ERROR 없이 DEBUG 한 줄만 남긴다`() {
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java))).thenThrow(java.io.IOException("unavailable"))
        val cursor = StorySearchCursor.fromSort(listOf(FieldValue.of(1.0), FieldValue.of(1L), FieldValue.of(UUID.randomUUID().toString()))).encode("왕국")
        val captured = java.util.concurrent.CopyOnWriteArrayList<io.sentry.SentryEvent>()
        io.sentry.Sentry.init { options ->
            options.dsn = "http://test@localhost/1"
            options.beforeSend = io.sentry.SentryOptions.BeforeSendCallback { event, _ -> captured.add(event); null }
        }
        val logger = org.slf4j.LoggerFactory.getLogger(com.knk.manyak.global.error.GlobalExceptionHandler::class.java) as ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        val level = logger.level
        logger.level = ch.qos.logback.classic.Level.DEBUG
        logger.addAppender(appender)
        try {
            // 응답 상태, code, 문구는 그대로다(STORY 4-2-3).
            client.get().uri("/api/v1/stories/search?q=왕국&cursor=$cursor").exchange().expectStatus().isEqualTo(503)
                .expectBody().jsonPath("$.code").isEqualTo("SERVICE_UNAVAILABLE")
                .jsonPath("$.message").isEqualTo("검색을 일시적으로 사용할 수 없습니다.")
        } finally {
            logger.detachAppender(appender)
            logger.level = level
            io.sentry.Sentry.close()
        }
        assertTrue(captured.isEmpty(), "Sentry 이벤트: ${captured.map { it.getTag("endpoint") }}")
        val line = appender.list.single()
        assertEquals(ch.qos.logback.classic.Level.DEBUG, line.level)
        assertNull(line.throwableProxy)
    }

    @Test
    fun `일반 제작 수정 공개 전환 좋아요 취소 삭제 닉네임은 커밋 후 색인한다`() {
        val user = users.save(User(nickname = "검색작가", status = UserStatus.ACTIVE))
        val created = general.createGeneralStory(
            CreateGeneralStoryRequest("왕국", "한 줄 소개", genres = listOf("판타지"),
                storySettings = GeneralStorySettingsInput("세계", "인물", "역할", "규칙"),
                startSettings = listOf(GeneralStartSettingInput(name = "시작", prologue = "프롤로그", startSituation = "상황", suggestedInputs = listOf("첫째", "둘째", "셋째")))),
            user.id,
        )
        val story = stories.findByPublicIdAndDeletedAtIsNull(UUID.fromString(created.id))!!
        indexed(story.id)
        assertFalse(reader.read(story.id)!!.visible)
        edit.updateStory(created.id, user.id, UpdateStoryRequest(title = "마법 왕국"))
        indexed(story.id)
        assertEquals("마법 왕국", reader.read(story.id)!!.title)
        edit.updateStory(created.id, user.id, UpdateStoryRequest(visibility = StoryVisibility.PUBLIC))
        indexed(story.id)
        assertTrue(reader.read(story.id)!!.visible)
        service.like(created.id, user.id)
        indexed(story.id)
        assertEquals(1L, reader.read(story.id)!!.likeCount)
        service.unlike(created.id, user.id)
        indexed(story.id)
        assertEquals(0L, reader.read(story.id)!!.likeCount)
        val other = stories.save(Story(userId = user.id, title = "다른 스토리"))
        profiles.updateProfile(user.id, UpdateProfileRequest(nickname = "새검색작가"))
        // 닉네임 변경은 소유 스토리를 묶음 색인 요청 하나로 보낸다(STORY 결정 27).
        verify(indexer, timeout(3000)).indexAll(anyList())
        @Suppress("UNCHECKED_CAST")
        val requested = mockingDetails(indexer).invocations.single { it.method.name == "indexAll" }.arguments[0] as List<Long>
        assertEquals(setOf(story.id, other.id), requested.toSet())
        assertEquals(2, requested.size)
        clearInvocations(indexer)
        assertEquals("새검색작가", reader.read(story.id)!!.author!!.nickname)
        edit.updateStory(created.id, user.id, UpdateStoryRequest(visibility = StoryVisibility.PRIVATE))
        indexed(story.id)
        assertFalse(reader.read(story.id)!!.visible)
        service.deleteStory(created.id, user.id)
        indexed(story.id)
        assertFalse(reader.read(story.id)!!.visible)
    }

    @Test
    fun `색인은 롤백과 트랜잭션 밖 이벤트를 무시하고 실패가 원 커밋을 깨지 않는다`() {
        TransactionTemplate(transactions).executeWithoutResult {
            events.publishEvent(StoryIndexRequestedEvent(9001))
            it.setRollbackOnly()
        }
        events.publishEvent(StoryIndexRequestedEvent(9002))
        verify(indexer, after(200).never()).index(9001)
        verify(indexer, never()).index(9002)
        doThrow(IllegalStateException("unavailable")).`when`(indexer).index(9003)
        assertDoesNotThrow {
            TransactionTemplate(transactions).executeWithoutResult { events.publishEvent(StoryIndexRequestedEvent(9003)) }
        }
        verify(indexer, timeout(3000)).index(9003)
    }

    @Test
    fun `색인 문서는 게스트 공개를 노출하고 초안 비공개 삭제를 숨기며 인물명을 포함한다`() {
        val user = users.save(User(nickname = "문서작가", status = UserStatus.ACTIVE))
        val samples = listOf(
            Story(userId = user.id, title = "공개", genre = "판타지, , 로맨스"),
            Story(userId = user.id, title = "초안", status = StoryStatus.DRAFT),
            Story(userId = user.id, title = "비공개", visibility = StoryVisibility.PRIVATE),
            Story(userId = user.id, title = "삭제", deletedAt = Instant.now()),
            Story(title = "게스트"),
            Story(title = "게스트 비공개", visibility = StoryVisibility.PRIVATE),
        ).map(stories::save)
        characters.save(StoryCharacter(story = samples.first(), name = "마법사"))
        assertEquals(listOf(true, false, false, false, true, false), samples.map { reader.read(it.id)!!.visible })
        assertNull(reader.read(samples[4].id)!!.author)
        val document = reader.read(samples.first().id)!!
        assertEquals(listOf("판타지", "로맨스"), document.genres)
        assertEquals(listOf("마법사"), document.characterNames)
        assertEquals("", document.oneLineIntro)
        assertNull(document.author!!.id)
    }

    @Test
    fun `간편 제작의 완성 저장은 인물과 함께 색인하고 replay는 다시 색인하지 않는다`() {
        val user = users.save(User(nickname = "간편검색작가", status = UserStatus.ACTIVE))
        val session = sessions.save(StoryCreationSession(userId = user.id, status = StoryCreationSessionStatus.STORYLINES_GENERATED))
        val storyline = storylines.save(StoryCreationStoryline(creationSession = session, storylineText = "마법 왕국", storylineOrder = 1))
        val body = """{"requestId":"${UUID.randomUUID()}","simpleCreationId":${session.id},"storylineId":${storyline.id},"additionalInfos":[]}"""
        fun complete() = client.post().uri("/api/v1/stories/simple")
            .header("Authorization", "Bearer ${jwt.issueAccessToken(user.publicId)}")
            .header("X-Manyak-Device-Id", "search-completion-test")
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(body).exchange().expectStatus().isCreated
        val result = complete().expectBody(SimpleStoryCreateResponse::class.java).returnResult().responseBody!!
        val story = stories.findByPublicIdAndDeletedAtIsNull(UUID.fromString(result.id))!!
        indexed(story.id)
        // KNK-2478 공개 검수: 승인 전에는 색인하되 검색 노출(visible)은 끈다. 승인 뒤 재색인 요청은 PublishReviewIntegrationTests가 본다.
        assertFalse(reader.read(story.id)!!.visible)
        complete()
        verify(indexer, after(200).never()).index(story.id)
    }

    @Test
    fun `표지 삭제는 검색 카드도 null로 갱신한다`() {
        val user = users.save(User(nickname = "표지검색작가", status = UserStatus.ACTIVE))
        val story = stories.save(Story(userId = user.id, title = "표지", thumbnailImageKey = "thumb_0001", thumbnailImageUrl = "https://example.com/cover.webp"))
        storyImages.deleteThumbnail(story.publicId.toString(), user.id)
        indexed(story.id)
        assertNull(reader.read(story.id)!!.thumbnailUrlSm)
    }

    @Test
    fun `검색 OpenAPI는 필수 q와 200 400 503 응답을 문서화한다`() {
        client.get().uri("/v3/api-docs").exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.paths['/api/v1/stories/search'].get.responses['200']").exists()
            .jsonPath("$.paths['/api/v1/stories/search'].get.responses['400']").exists()
            .jsonPath("$.paths['/api/v1/stories/search'].get.responses['503']").exists()
            .jsonPath("$.paths['/api/v1/stories/search'].get.parameters[?(@.name == 'q')].required").isEqualTo(listOf(true))
    }

    /** 검색 엔드포인트가 어느 컨트롤러에 있든 OpenAPI 계약은 같아야 한다(KNK-2062). 태그, operationId, 파라미터, 응답 스키마를 고정한다. */
    @Test
    fun `검색 OpenAPI는 Stories 태그와 operationId searchStories 파라미터 응답 스키마를 유지한다`() {
        val get = "$.paths['/api/v1/stories/search'].get"
        client.get().uri("/v3/api-docs").exchange().expectStatus().isOk.expectBody()
            .jsonPath("$get.tags").isEqualTo(listOf("Stories"))
            .jsonPath("$.tags[?(@.name == 'Stories')].description").isEqualTo(listOf("스토리 API"))
            .jsonPath("$get.operationId").isEqualTo("searchStories")
            .jsonPath("$get.summary").isEqualTo("공개 스토리 검색")
            .jsonPath("$get.description").isEqualTo("검색어는 trim 후 2~100자이며 관련도순으로 반환합니다. 다음 페이지는 같은 q와 nextCursor를 사용합니다. 검색 저장소 장애 중 커서 없는 요청은 DB 부분 일치 최신순 한 페이지를 nextCursor 없이 반환합니다. 유효한 회원 토큰이 있으면 그 회원이 차단한 작성자의 스토리를 빼며, 이때 페이지가 limit보다 짧아도 nextCursor가 있을 수 있습니다.")
            .jsonPath("$get.parameters.length()").isEqualTo(3)
            .jsonPath("$get.parameters[0].name").isEqualTo("q")
            .jsonPath("$get.parameters[0].in").isEqualTo("query")
            .jsonPath("$get.parameters[0].description").isEqualTo("검색어(trim 후 2~100자)")
            .jsonPath("$get.parameters[0].required").isEqualTo(true)
            .jsonPath("$get.parameters[0].schema.type").isEqualTo("string")
            .jsonPath("$get.parameters[1].name").isEqualTo("limit")
            .jsonPath("$get.parameters[1].required").isEqualTo(false)
            .jsonPath("$get.parameters[1].schema.type").isEqualTo("integer")
            .jsonPath("$get.parameters[1].schema.default").isEqualTo(20)
            .jsonPath("$get.parameters[2].name").isEqualTo("cursor")
            .jsonPath("$get.parameters[2].required").isEqualTo(false)
            .jsonPath("$get.parameters[2].schema.type").isEqualTo("string")
            .jsonPath("$get.responses['200'].description").isEqualTo("검색 성공")
            .jsonPath("$get.responses['200'].content['*/*'].schema['\$ref']").isEqualTo("#/components/schemas/StoryPageResponse")
            .jsonPath("$get.responses['400'].description").isEqualTo("검색어·커서 형식 오류")
            .jsonPath("$get.responses['400'].content").doesNotExist()
            .jsonPath("$get.responses['503'].description").isEqualTo("검색 미설정 또는 저장소 장애 중 커서 요청")
            .jsonPath("$get.responses['503'].content").doesNotExist()
    }

    private fun indexed(id: Long) {
        verify(indexer, timeout(3000)).index(id)
        clearInvocations(indexer)
    }
    private fun capturedRequest(): SearchRequest {
        val captor = ArgumentCaptor.forClass(SearchRequest::class.java)
        verify(openSearch).search(captor.capture(), eq(StorySearchDocument::class.java))
        return captor.value
    }
    private fun response(hits: List<Hit<StorySearchDocument>>): SearchResponse<StorySearchDocument> =
        SearchResponse.Builder<StorySearchDocument>().took(1).timedOut(false)
            .shards { it.total(1).successful(1).failed(0) }.hits { it.hits(hits) }.build()
}

class StorySearchOriginalUnconfiguredIntegrationTests : AlternateConfigIntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var stories: StoryRepository
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var openSearch: OpenSearchClient
    @Autowired private lateinit var indexer: StorySearchIndexer

    @Test
    fun `공식 계정 설정이 비면 검색 카드의 isOriginal은 false다`() {
        cleaner.cleanAll()
        val member = users.save(User(nickname = "일반작가"))
        val story = stories.save(Story(userId = member.id, title = "회원 왕국"))
        val document = StorySearchDocument(publicId = story.publicId.toString(), title = story.title, visible = true)
        val hit = Hit.Builder<StorySearchDocument>().index("stories-dev").id(document.publicId).source(document).build()
        val response = SearchResponse.Builder<StorySearchDocument>().took(1).timedOut(false)
            .shards { it.total(1).successful(1).failed(0) }.hits { it.hits(listOf(hit)) }.build()
        `when`(openSearch.search(any(SearchRequest::class.java), eq(StorySearchDocument::class.java))).thenReturn(response)

        client.get().uri("/api/v1/stories/search?q=왕국").exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.items[0].isOriginal").isEqualTo(false)
            .jsonPath("$.items[0].original").doesNotExist()
    }
}
