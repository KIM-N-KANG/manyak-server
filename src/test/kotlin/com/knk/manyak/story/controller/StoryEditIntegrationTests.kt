package com.knk.manyak.story.controller

import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.image.service.UploadedImageStorage
import com.knk.manyak.image.service.UploadedObject
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.entity.StoryCharacter
import com.knk.manyak.story.entity.StoryCharacterImage
import com.knk.manyak.story.entity.StoryEnding
import com.knk.manyak.story.entity.StoryMainEvent
import com.knk.manyak.story.entity.StorySetting
import com.knk.manyak.story.entity.StoryStartSetting
import com.knk.manyak.story.dto.PublishReviewStatus
import com.knk.manyak.story.dto.StoryStatus
import com.knk.manyak.story.entity.StorySuggestedInput
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.repository.StoryCharacterImageRepository
import com.knk.manyak.story.repository.StoryCharacterRepository
import com.knk.manyak.story.repository.StoryEndingRepository
import com.knk.manyak.story.repository.StoryMainEventRepository
import com.knk.manyak.story.snapshot.StoryPublicSnapshot
import com.knk.manyak.story.entity.StoryPublicSnapshotRow
import com.knk.manyak.story.repository.StoryPublicSnapshotRepository
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.story.repository.StorySettingRepository
import com.knk.manyak.story.repository.StoryStartSettingRepository
import com.knk.manyak.story.repository.StorySuggestedInputRepository
import com.knk.manyak.story.service.StoryPublicSnapshotService
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.MockedBoundaryIntegrationTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient

/**
 * 스토리 수정(GET /stories/{id}/edit · PATCH /stories/{id}, 스펙 §4-3-8·§4-8, KNK-404) 통합 테스트.
 * 편집 폼 왕복(통글 4필드 포함)·부분 갱신(보낸 필드만 교체)·소유권 403·검증 400을 확인한다.
 */
class StoryEditIntegrationTests : MockedBoundaryIntegrationTest() {
    @Autowired private lateinit var providedGenreTags: com.knk.manyak.story.repository.StoryCreationTagRepository
    @Autowired private lateinit var approvals: com.knk.manyak.support.SubmissionApprovalTestSupport
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("storyModerationExecutor")
    private lateinit var moderationExecutor: java.util.concurrent.Executor


    @Autowired private lateinit var uploadedImageStorage: UploadedImageStorage

    @Autowired private lateinit var restTestClient: RestTestClient
    @Autowired private lateinit var storyRepository: StoryRepository
    @Autowired private lateinit var storySettingRepository: StorySettingRepository
    @Autowired private lateinit var storyStartSettingRepository: StoryStartSettingRepository
    @Autowired private lateinit var storySuggestedInputRepository: StorySuggestedInputRepository
    @Autowired private lateinit var storyMainEventRepository: StoryMainEventRepository
    @Autowired private lateinit var storyEndingRepository: StoryEndingRepository
    @Autowired private lateinit var storyCharacterRepository: StoryCharacterRepository
    @Autowired private lateinit var storyCharacterImageRepository: StoryCharacterImageRepository
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var jwtTokenProvider: JwtTokenProvider
    @Autowired private lateinit var snapshotService: StoryPublicSnapshotService
    @Autowired private lateinit var snapshotRepository: StoryPublicSnapshotRepository
    @Autowired private lateinit var databaseCleaner: DatabaseCleaner

    @BeforeEach
    fun setUp() {
        com.knk.manyak.support.stopExecuting(moderationExecutor)
        databaseCleaner.cleanAll()
        `when`(uploadedImageStorage.isEnabled()).thenReturn(true)
        `when`(uploadedImageStorage.serveUrlOf(anyString())).thenAnswer { "https://cdn.test/${it.arguments[0]}" }
        `when`(uploadedImageStorage.head(anyString())).thenReturn(UploadedObject("image/webp", 1024))
    }
    @AfterEach fun tearDown() = databaseCleaner.cleanAll()

    private fun seedStory(userId: Long? = null): Story {
        val story = storyRepository.save(
            Story(userId = userId, title = "잿빛 왕관", oneLineIntro = "몰락한 왕국의 이야기", description = "설명", genre = "다크 판타지, 미스터리"),
        )
        storySettingRepository.save(
            StorySetting(story = story, worldSetting = "몰락한 왕국", characterSetting = "기사", userRoleSetting = "추적자", ruleSetting = "규칙"),
        )
        val startSetting = storyStartSettingRepository.save(
            StoryStartSetting(story = story, name = "장례식 날", prologue = "비가 내린다", startSituation = "늦은 밤"),
        )
        storySuggestedInputRepository.saveAll(
            listOf("주변을 본다", "편지를 읽는다", "기사에게 묻는다").mapIndexed { i, t ->
                StorySuggestedInput(startSetting = startSetting, inputText = t, inputOrder = (i + 1).toShort())
            },
        )
        storyMainEventRepository.save(
            StoryMainEvent(story = story, name = "편지 발견", description = "편지를 찾는다", keySentence = "편지를 연다", sortOrder = 0),
        )
        storyEndingRepository.save(
            StoryEnding(startSetting = startSetting, name = "왕좌를 되찾다", minTurns = 10, achievementCondition = "왕좌를 되찾는다", epilogue = "대관식", sortOrder = 1),
        )
        return story
    }

    private fun tokenFor(user: User): String = jwtTokenProvider.issueAccessToken(user.publicId)

    @Test
    fun `소유자 없는 스토리의 수정 폼은 통글 4필드까지 전체를 왕복한다`() {
        val story = seedStory(userId = null)

        restTestClient.get()
            .uri("/api/v1/stories/${story.publicId}/edit")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.title").isEqualTo("잿빛 왕관")
            .jsonPath("$.genres.length()").isEqualTo(2)
            .jsonPath("$.storySettings.worldSetting").isEqualTo("몰락한 왕국")
            .jsonPath("$.storySettings.ruleSetting").isEqualTo("규칙")
            // 시작 설정 복수화(KNK-515): 추천 입력·엔딩은 각 시작 설정에 중첩된다. 주요 사건은 스토리 스코프로 top-level.
            .jsonPath("$.startSettings.length()").isEqualTo(1)
            .jsonPath("$.startSettings[0].id").isNotEmpty
            .jsonPath("$.startSettings[0].name").isEqualTo("장례식 날")
            .jsonPath("$.startSettings[0].suggestedInputs.length()").isEqualTo(3)
            .jsonPath("$.mainEvents[0].name").isEqualTo("편지 발견")
            .jsonPath("$.startSettings[0].endings[0].name").isEqualTo("왕좌를 되찾다")
            .jsonPath("$.startSettings[0].endings[0].requirement.minTurns").isEqualTo(10)
    }

    @Test
    fun `회원 소유 스토리의 수정 폼은 소유자만 조회하고 타인·익명은 403이다`() {
        val owner = userRepository.save(User(nickname = "소유자", status = UserStatus.ACTIVE))
        val other = userRepository.save(User(nickname = "타인", status = UserStatus.ACTIVE))
        val story = seedStory(userId = owner.id)

        restTestClient.get().uri("/api/v1/stories/${story.publicId}/edit")
            .header("Authorization", "Bearer ${tokenFor(owner)}")
            .exchange().expectStatus().isOk

        restTestClient.get().uri("/api/v1/stories/${story.publicId}/edit")
            .header("Authorization", "Bearer ${tokenFor(other)}")
            .exchange().expectStatus().isForbidden

        restTestClient.get().uri("/api/v1/stories/${story.publicId}/edit")
            .exchange().expectStatus().isForbidden
    }

    @Test
    fun `공개 상태가 아닌 소유자 없는 스토리의 수정 폼은 익명과 회원 모두 404다`() {
        // 반려되어 비공개가 된 게스트 스토리의 내용이 수정 폼으로 새지 않게 한다(KNK-2502, STORY 4-2-16).
        // 서버는 게스트 본인을 식별하지 못하므로 익명 요청도 막고, 게스트는 이관 뒤 소유자로 연다.
        val member = userRepository.save(User(nickname = "회원", status = UserStatus.ACTIVE))
        val hidden = listOf(
            StoryVisibility.PRIVATE to PublishReviewStatus.REJECTED,
            StoryVisibility.PRIVATE to null,
            StoryVisibility.PUBLIC to PublishReviewStatus.PENDING,
        ).map { (visibility, flag) ->
            seedStory(userId = null).also {
                it.visibility = visibility
                it.publishReviewStatus = flag
                storyRepository.save(it)
            }
        }

        for (story in hidden) {
            restTestClient.get().uri("/api/v1/stories/${story.publicId}/edit")
                .exchange().expectStatus().isNotFound
            restTestClient.get().uri("/api/v1/stories/${story.publicId}/edit")
                .header("Authorization", "Bearer ${tokenFor(member)}")
                .exchange().expectStatus().isNotFound
        }
    }

    @Test
    fun `회원이 소유자 없는(게스트) 스토리의 수정 폼을 조회하면 403이다`() {
        // 교차 접근 차단(§4-5, KNK-480): 인증 회원은 게스트가 만든 NULL 소유 스토리를 수정할 수 없다(이관 후 접근).
        val member = userRepository.save(User(nickname = "회원", status = UserStatus.ACTIVE))
        val story = seedStory(userId = null)

        restTestClient.get().uri("/api/v1/stories/${story.publicId}/edit")
            .header("Authorization", "Bearer ${tokenFor(member)}")
            .exchange().expectStatus().isForbidden
    }

    @Test
    fun `정지된 소유자의 수정 요청은 403이고 탈퇴한 소유자는 401이며 값이 바뀌지 않는다`() {
        // 정지 계정 소모·쓰기 차단(스펙 §4-5 B20, KNK-499). 공개 전환이 콘텐츠 공개 행위라 수정 API도 공통 게이트 대상이다.
        val suspended = userRepository.save(User(nickname = "정지자", status = UserStatus.SUSPENDED))
        val suspendedStory = seedStory(userId = suspended.id)

        restTestClient.patch().uri("/api/v1/stories/${suspendedStory.publicId}")
            .header("Authorization", "Bearer ${tokenFor(suspended)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"visibility":"PUBLIC","title":"바뀐 제목"}""")
            .exchange().let { approvals.complete(it, edit = true) }.expectStatus().isForbidden

        val deleted = userRepository.save(User(nickname = "탈퇴자", status = UserStatus.DELETED))
        val deletedStory = seedStory(userId = deleted.id)

        restTestClient.patch().uri("/api/v1/stories/${deletedStory.publicId}")
            .header("Authorization", "Bearer ${tokenFor(deleted)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"visibility":"PUBLIC","title":"바뀐 제목"}""")
            .exchange().let { approvals.complete(it, edit = true) }.expectStatus().isUnauthorized

        val reloadedSuspended = storyRepository.findById(suspendedStory.id).get()
        val reloadedDeleted = storyRepository.findById(deletedStory.id).get()
        assertEquals(suspendedStory.title, reloadedSuspended.title)
        assertEquals(suspendedStory.visibility, reloadedSuspended.visibility)
        assertEquals(deletedStory.title, reloadedDeleted.title)
        assertEquals(deletedStory.visibility, reloadedDeleted.visibility)
    }

    @Test
    fun `소유자는 수정 API로 공개 전환하고 되돌릴 수 있으며 읽기 가시성에 즉시 반영된다`() {
        // 공개 전환은 별도 엔드포인트가 아니라 이 수정 API의 visibility 부분 갱신이다(스펙 §4-3-8·B26, KNK-1021).
        val owner = userRepository.save(User(nickname = "소유자", status = UserStatus.ACTIVE))
        val other = userRepository.save(User(nickname = "타인", status = UserStatus.ACTIVE))
        val story = seedStory(userId = owner.id)
        storyRepository.save(story.apply { visibility = StoryVisibility.PRIVATE })

        // 비공개인 동안에는 타인이 상세를 볼 수 없다(존재 여부 비노출 404).
        restTestClient.get().uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", "Bearer ${tokenFor(other)}")
            .exchange().expectStatus().isNotFound

        restTestClient.patch().uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", "Bearer ${tokenFor(owner)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"visibility":"PUBLIC"}""")
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isOk
            .expectBody()
            // 응답(편집 폼)에도 실려 폼 왕복이 보장된다.
            .jsonPath("$.visibility").isEqualTo("PUBLIC")

        assertEquals(StoryVisibility.PUBLIC, storyRepository.findById(story.id).get().visibility)

        // 전환 즉시 읽기 가시성에 반영된다 — 타인이 이제 상세를 볼 수 있다.
        restTestClient.get().uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", "Bearer ${tokenFor(other)}")
            .exchange().expectStatus().isOk

        // 되돌림(PUBLIC → PRIVATE)도 같은 경로다.
        restTestClient.patch().uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", "Bearer ${tokenFor(owner)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"visibility":"PRIVATE"}""")
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.visibility").isEqualTo("PRIVATE")

        restTestClient.get().uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", "Bearer ${tokenFor(other)}")
            .exchange().expectStatus().isNotFound
    }

    @Test
    fun `게스트는 소유자 없는 스토리를 공개로 바꿀 수 없고 401이다`() {
        val story = seedStory(userId = null)
        restTestClient.patch().uri("/api/v1/stories/${story.publicId}")
            .contentType(MediaType.APPLICATION_JSON).body("""{"visibility":"PUBLIC"}""")
            .exchange().expectStatus().isUnauthorized
    }

    @Test
    fun `게스트도 소유자 없는 스토리의 다른 필드는 수정할 수 없다`() {
        val story = seedStory(userId = null)
        restTestClient.patch().uri("/api/v1/stories/${story.publicId}")
            .contentType(MediaType.APPLICATION_JSON).body("""{"title":"변경"}""")
            .exchange().expectStatus().isUnauthorized
    }

    @Test
    fun `타인은 공개 전환할 수 없고 403이며 공개 범위가 그대로다`() {
        val owner = userRepository.save(User(nickname = "소유자", status = UserStatus.ACTIVE))
        val other = userRepository.save(User(nickname = "타인", status = UserStatus.ACTIVE))
        val story = seedStory(userId = owner.id)
        storyRepository.save(story.apply { visibility = StoryVisibility.PRIVATE })

        restTestClient.patch().uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", "Bearer ${tokenFor(other)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"visibility":"PUBLIC"}""")
            .exchange().let { approvals.complete(it, edit = true) }.expectStatus().isForbidden

        // 익명 요청도 회원 소유 스토리는 수정할 수 없다(기존 수정 API 소유권 관례).
        restTestClient.patch().uri("/api/v1/stories/${story.publicId}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"visibility":"PUBLIC"}""")
            .exchange().let { approvals.complete(it, edit = true) }.expectStatus().isUnauthorized

        assertEquals(StoryVisibility.PRIVATE, storyRepository.findById(story.id).get().visibility)
    }

    @Test
    fun `visibility를 생략하면 공개 범위는 바뀌지 않는다`() {
        // 부분 갱신 의미론: 미전송 필드는 유지다(null 명시 전송도 미전송과 동일).
        val story = seedStory(userId = owner().id)
        storyRepository.save(story.apply { visibility = StoryVisibility.PRIVATE })

        restTestClient.patch().uri("/api/v1/stories/${story.publicId}").header("Authorization", approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"title":"새 제목","visibility":null}""")
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.title").isEqualTo("새 제목")
            .jsonPath("$.visibility").isEqualTo("PRIVATE")

        assertEquals(StoryVisibility.PRIVATE, storyRepository.findById(story.id).get().visibility)
    }

    @Test
    fun `알 수 없는 visibility 값은 400이고 공개 범위는 그대로다`() {
        // 새 와이어 enum이 역직렬화 실패로 500이 되지 않는지 고정한다(GlobalExceptionHandler가 400으로 변환).
        val story = seedStory(userId = owner().id)
        storyRepository.save(story.apply { visibility = StoryVisibility.PRIVATE })

        restTestClient.patch().uri("/api/v1/stories/${story.publicId}").header("Authorization", approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"visibility":"EVERYONE"}""")
            .exchange().let { approvals.complete(it, edit = true) }.expectStatus().isBadRequest

        assertEquals(StoryVisibility.PRIVATE, storyRepository.findById(story.id).get().visibility)
    }

    @Test
    fun `PUBLISHED가 아닌 스토리의 공개 범위 변경은 400이고 값이 바뀌지 않는다`() {
        // 읽기 게이트가 PUBLISHED && PUBLIC이라 DRAFT에 PUBLIC을 저장하면 "공개인데 404"인 모순 상태가 된다.
        // 발행(status 전환)은 이 API의 범위가 아니므로 전환 자체를 400으로 거부한다(KNK-1021 리뷰).
        val story = seedStory(userId = owner().id)
        storyRepository.save(story.apply { status = StoryStatus.DRAFT; visibility = StoryVisibility.PRIVATE })

        restTestClient.patch().uri("/api/v1/stories/${story.publicId}").header("Authorization", approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"visibility":"PUBLIC"}""")
            .exchange().let { approvals.complete(it, edit = true) }.expectStatus().isBadRequest

        val reloaded = storyRepository.findById(story.id).get()
        assertEquals(StoryVisibility.PRIVATE, reloaded.visibility)
        assertEquals(StoryStatus.DRAFT, reloaded.status)
    }

    @Test
    fun `PUBLISHED가 아닌 스토리도 visibility를 빼면 다른 필드는 정상 수정된다`() {
        // 게이트는 공개 범위 변경만 막는다. DRAFT 스토리의 일반 편집까지 막으면 레거시 스토리를 손볼 수 없다.
        val story = seedStory(userId = owner().id)
        storyRepository.save(story.apply { status = StoryStatus.DRAFT; visibility = StoryVisibility.PRIVATE })

        restTestClient.patch().uri("/api/v1/stories/${story.publicId}").header("Authorization", approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"title":"초안도 고칠 수 있다"}""")
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.title").isEqualTo("초안도 고칠 수 있다")
            .jsonPath("$.visibility").isEqualTo("PRIVATE")

        assertEquals(StoryVisibility.PRIVATE, storyRepository.findById(story.id).get().visibility)
    }

    @Test
    fun `PUBLISHED가 아닌 스토리도 현재와 같은 visibility를 실어 보내면 통과한다`() {
        // 수정 폼 응답이 visibility를 싣기 때문에(폼 왕복) 프론트가 전체 폼을 되돌려보내면 값이 그대로 실려 온다.
        // 실제 전환이 아닌 이 무변경 전송까지 400으로 막으면 DRAFT 스토리는 폼 저장 자체가 불가능해진다.
        val story = seedStory(userId = owner().id)
        storyRepository.save(story.apply { status = StoryStatus.DRAFT; visibility = StoryVisibility.PRIVATE })

        restTestClient.patch().uri("/api/v1/stories/${story.publicId}").header("Authorization", approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"title":"폼 왕복 저장","visibility":"PRIVATE"}""")
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.title").isEqualTo("폼 왕복 저장")
            .jsonPath("$.visibility").isEqualTo("PRIVATE")
    }

    // ---- [KNK-1065] 마지막 공개 버전 스냅샷 갱신 ----

    /** 스토리 애그리거트 전체를 한 번에 덮는 PATCH 본문. */
    private fun patchAll(
        story: Story,
        startSettingPublicId: String,
        title: String,
        prologue: String,
        endingName: String,
        accessToken: String? = null,
    ) {
        com.knk.manyak.support.seedProvidedGenres(providedGenreTags, "$title 장르")
        restTestClient.patch()
            .uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", accessToken?.let { "Bearer $it" } ?: approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body(
                """
                {
                  "title": "$title",
                  "genres": ["$title 장르"],
                  "storySettings": {"worldSetting":"$title 세계관","characterSetting":"인물","userRoleSetting":"역할","ruleSetting":"규칙"},
                  "mainEvents": [{"name":"$title 사건","description":"설명","keySentence":"문장"}],
                  "startSettings": [
                    {
                      "id": "$startSettingPublicId",
                      "name": "장례식 날",
                      "prologue": "$prologue",
                      "startSituation": "늦은 밤",
                      "suggestedInputs": ["하나", "둘", "셋"],
                      "endings": [ {"name":"$endingName","requirement":{"minTurns":3,"achievementCondition":"조건"},"epilogue":"에필로그"} ]
                    }
                  ]
                }
                """.trimIndent(),
            )
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isOk
    }

    @Test
    fun `공개 스토리를 수정하면 마지막 공개 버전 스냅샷이 함께 갱신된다`() {
        val story = seedStory(userId = owner().id)
        val startSetting = storyStartSettingRepository.findAllByStoryIdOrderByIdAsc(story.id).single()

        patchAll(story, startSetting.publicId.toString(), "v2 제목", "v2 프롤로그", "v2 엔딩")

        val snapshot = snapshotService.findByStoryId(story.id)!!
        assertEquals("v2 제목", snapshot.title)
        assertEquals("v2 제목 장르", snapshot.genre)
        assertEquals("v2 제목 세계관", snapshot.storySettings.worldSetting)
        assertEquals(listOf("v2 제목 사건"), snapshot.mainEvents.map { it.name })
        // 시작 설정은 in-place 갱신이라 내부 id가 보존된다 — 진행 중 채팅이 이 id로 스냅샷을 찾는다.
        assertEquals(startSetting.id, snapshot.startSettings.single().id)
        assertEquals("v2 프롤로그", snapshot.startSettings.single().prologue)
        assertEquals(listOf("하나", "둘", "셋"), snapshot.startSettings.single().suggestedInputs)
        assertEquals(listOf("v2 엔딩"), snapshot.startSettings.single().endings.map { it.name })
        // 엔딩은 전체 교체로 행이 새로 생기므로, 스냅샷의 엔딩 id도 새 행을 가리켜야 한다.
        assertEquals(
            storyEndingRepository.findByStartSettingIdAndEnabledTrueOrderBySortOrderAsc(startSetting.id).single().id,
            snapshot.startSettings.single().endings.single().id,
        )
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = [true, false])
    fun `공개 스냅샷 없는 스토리를 비공개로 저장하면 변경 전 내용을 보존한다`(editContent: Boolean) {
        val story = seedStory(userId = owner().id)
        assertEquals(null, snapshotService.findByStoryId(story.id))
        val titleEdit = if (editContent) ",\"title\":\"비공개 개작\"" else ""
        restTestClient.patch()
            .uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"visibility":"PRIVATE"$titleEdit}""")
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isOk
        assertEquals(StoryVisibility.PRIVATE, storyRepository.findById(story.id).orElseThrow().visibility)
        assertEquals(story.title, snapshotService.findByStoryId(story.id)!!.title)
    }

    @Test
    fun `비공개로 전환하며 고친 값은 스냅샷에 들어가지 않는다`() {
        val story = seedStory(userId = owner().id)
        val startSetting = storyStartSettingRepository.findAllByStoryIdOrderByIdAsc(story.id).single()
        patchAll(story, startSetting.publicId.toString(), "공개 제목", "공개 프롤로그", "공개 엔딩")

        // 같은 요청에서 비공개로 내리고 값을 고친다 — 갱신은 저장 시점의 공개 상태로 판정하므로 no-op이어야 한다.
        restTestClient.patch()
            .uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"visibility":"PRIVATE","title":"비공개 개작 제목"}""")
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isOk

        val reloaded = storyRepository.findById(story.id).get()
        assertEquals("비공개 개작 제목", reloaded.title)
        assertEquals("공개 제목", snapshotService.findByStoryId(story.id)!!.title)
    }

    @Test
    fun `다시 공개로 되돌리면 그 시점 값이 새 스냅샷이 된다`() {
        // 공개 전환이 있는 시나리오라 회원 소유 스토리로 심는다(게스트는 PUBLIC 지정 불가, KNK-149).
        val owner = userRepository.save(User(nickname = "소유자", status = UserStatus.ACTIVE))
        val token = tokenFor(owner)
        val story = seedStory(userId = owner.id)
        val startSetting = storyStartSettingRepository.findAllByStoryIdOrderByIdAsc(story.id).single()
        patchAll(story, startSetting.publicId.toString(), "공개 제목", "공개 프롤로그", "공개 엔딩", accessToken = token)
        restTestClient.patch()
            .uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", "Bearer $token")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"visibility":"PRIVATE","title":"개작 제목"}""")
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isOk

        restTestClient.patch()
            .uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", "Bearer $token")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"visibility":"PUBLIC"}""")
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isOk

        // 다시 공개하면 개작본이 곧 현재 공개본이다.
        assertEquals("개작 제목", snapshotService.findByStoryId(story.id)!!.title)
    }

    @Test
    fun `없는 스토리의 수정 폼은 404다`() {
        restTestClient.get().uri("/api/v1/stories/00000000-0000-0000-0000-000000000000/edit")
            .exchange().expectStatus().isNotFound
    }

    @Test
    fun `부분 갱신은 보낸 필드만 교체하고 id 매칭 시작 설정은 identity 보존 후 자식 전체 교체한다`() {
        val story = seedStory(userId = owner().id)
        val startSetting = storyStartSettingRepository.findAllByStoryIdOrderByIdAsc(story.id).single()
        val internalIdBefore = startSetting.id

        restTestClient.patch()
            .uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body(
                """
                {
                  "title": "새 제목",
                  "startSettings": [
                    {
                      "id": "${startSetting.publicId}",
                      "name": "장례식 날",
                      "prologue": "비가 내린다",
                      "startSituation": "늦은 밤",
                      "suggestedInputs": ["주변을 본다", "편지를 읽는다", "기사에게 묻는다"],
                      "endings": [ {"name":"새 엔딩","requirement":{"minTurns":3,"achievementCondition":"조건"},"epilogue":"에필로그"} ]
                    }
                  ]
                }
                """.trimIndent(),
            )
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.title").isEqualTo("새 제목")
            // 보내지 않은 스토리 설정은 유지된다.
            .jsonPath("$.storySettings.worldSetting").isEqualTo("몰락한 왕국")
            // id 매칭이면 같은 시작 설정을 in-place 갱신하고, 추천 입력·엔딩은 전체 교체된다.
            .jsonPath("$.startSettings.length()").isEqualTo(1)
            .jsonPath("$.startSettings[0].id").isEqualTo(startSetting.publicId.toString())
            .jsonPath("$.startSettings[0].suggestedInputs.length()").isEqualTo(3)
            .jsonPath("$.startSettings[0].endings.length()").isEqualTo(1)
            .jsonPath("$.startSettings[0].endings[0].name").isEqualTo("새 엔딩")
            .jsonPath("$.startSettings[0].endings[0].requirement.minTurns").isEqualTo(3)

        assertEquals("새 제목", storyRepository.findById(story.id).get().title)
        // id 매칭 in-place 갱신이므로 시작 설정 행 identity(내부 id)가 보존된다(진행 중 채팅의 start_setting_id 참조 유지).
        val afterSync = storyStartSettingRepository.findAllByStoryIdOrderByIdAsc(story.id).single()
        assertEquals(internalIdBefore, afterSync.id)
    }

    @Test
    fun `id 없는 시작 설정은 신규 추가되고 요청에서 빠진 기존은 삭제된다`() {
        val story = seedStory(userId = owner().id)
        val existing = storyStartSettingRepository.findAllByStoryIdOrderByIdAsc(story.id).single()

        // 기존(id 지정) 대신 id 없는 새 시작 설정 하나만 보내면: 기존은 삭제, 새것 1개만 남는다.
        restTestClient.patch()
            .uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body(
                """
                {
                  "startSettings": [
                    {
                      "name": "새 시작",
                      "prologue": "새 프롤로그",
                      "startSituation": "새 상황",
                      "suggestedInputs": ["가", "나", "다"],
                      "endings": []
                    }
                  ]
                }
                """.trimIndent(),
            )
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.startSettings.length()").isEqualTo(1)
            .jsonPath("$.startSettings[0].name").isEqualTo("새 시작")

        val remaining = storyStartSettingRepository.findAllByStoryIdOrderByIdAsc(story.id)
        assertEquals(1, remaining.size)
        // 기존 시작 설정 행은 삭제되고 새 행으로 교체됐다(내부 id·publicId 모두 달라짐).
        assertEquals(false, remaining.single().publicId == existing.publicId)
        // 삭제된 시작 설정의 자식(추천 입력·엔딩)도 함께 정리된다.
        assertEquals(0, storyEndingRepository.findAll().count { it.startSetting.id == existing.id })
        assertEquals(0, storySuggestedInputRepository.findAll().count { it.startSetting.id == existing.id })
    }

    @Test
    fun `이 스토리에 속하지 않는 시작 설정 id로 수정하면 400이다`() {
        val story = seedStory(userId = owner().id)

        restTestClient.patch()
            .uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body(
                """
                {
                  "startSettings": [
                    {
                      "id": "00000000-0000-0000-0000-000000000000",
                      "name": "남의 시작",
                      "prologue": "p",
                      "startSituation": "s",
                      "suggestedInputs": ["가", "나", "다"],
                      "endings": []
                    }
                  ]
                }
                """.trimIndent(),
            )
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isBadRequest
    }

    @Test
    fun `회원 소유 스토리는 타인이 수정하면 403이다`() {
        val owner = userRepository.save(User(nickname = "소유자", status = UserStatus.ACTIVE))
        val other = userRepository.save(User(nickname = "타인", status = UserStatus.ACTIVE))
        val story = seedStory(userId = owner.id)

        restTestClient.patch()
            .uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", "Bearer ${tokenFor(other)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{ "title": "탈취 시도" }""")
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isForbidden
    }

    @Test
    fun `요청 내 시작 설정 id가 중복되면 400이고 저장되지 않는다`() {
        // 전체 교체 계약에서 중복 id는 같은 행을 두 번 덮어 하나를 조용히 잃으므로 400으로 거부한다(silent wipe 방지).
        val story = seedStory(userId = owner().id)
        val startSetting = storyStartSettingRepository.findAllByStoryIdOrderByIdAsc(story.id).single()

        restTestClient.patch()
            .uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body(
                """
                {
                  "startSettings": [
                    { "id": "${startSetting.publicId}", "name": "A", "prologue": "p", "startSituation": "s", "suggestedInputs": ["가","나","다"], "endings": [] },
                    { "id": "${startSetting.publicId}", "name": "B", "prologue": "p", "startSituation": "s", "suggestedInputs": ["가","나","다"], "endings": [] }
                  ]
                }
                """.trimIndent(),
            )
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isBadRequest

        // 원본 시작 설정은 그대로 보존된다.
        assertEquals("장례식 날", storyStartSettingRepository.findAllByStoryIdOrderByIdAsc(story.id).single().name)
    }

    @Test
    fun `시작 설정의 추천 입력을 3개가 아닌 값으로 보내면 400이다`() {
        val story = seedStory(userId = owner().id)

        restTestClient.patch()
            .uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body(
                """{ "startSettings": [ {"name":"n","prologue":"p","startSituation":"s","suggestedInputs":["하나","둘"],"endings":[]} ] }""",
            )
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isBadRequest
    }

    @Test
    fun `빈 제목으로 수정하면 400이다`() {
        val story = seedStory(userId = owner().id)

        restTestClient.patch()
            .uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", approvals.bearer(story.userId!!))
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{ "title": "   " }""")
            .exchange().let { approvals.complete(it, edit = true) }
            .expectStatus().isBadRequest
    }

    // ---- 인물 편집(KNK-1391, 스펙 §4-3-8 스토리 수정) ----

    private fun owner(nickname: String = "소유자") =
        userRepository.save(User(nickname = nickname, status = UserStatus.ACTIVE))

    private fun seedCharacter(story: Story, name: String): StoryCharacter =
        storyCharacterRepository.save(StoryCharacter(story = story, name = name))

    private fun seedImage(character: StoryCharacter, imageName: String, sortOrder: Int = 0): StoryCharacterImage =
        storyCharacterImageRepository.save(
            StoryCharacterImage(
                character = character,
                imageName = imageName,
                imageUrl = "https://cdn.test/characters/uploaded/${character.story.publicId}/$imageName.webp",
                sortOrder = sortOrder,
            ),
        )

    private fun patchCharacters(story: Story, user: User, body: String) =
        restTestClient.patch()
            .uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", "Bearer ${tokenFor(user)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body(body)
            .exchange().let { approvals.complete(it, edit = true) }

    private fun storyCharacterKey(story: Story) = "characters/uploaded/${story.publicId}/new-face.webp"

    private fun draftCharacterKey(user: User) = "characters/uploaded/drafts/${user.publicId}/new-face.webp"

    @Test
    fun `등록 때 없던 인물을 이미지와 함께 추가한다`() {
        // 이게 이 티켓의 핵심이다: 인물 행을 만들 길이 없으면 그 스토리는 인물 이미지를 영영 못 붙인다.
        val user = owner()
        val story = seedStory(userId = user.id)

        patchCharacters(
            story,
            user,
            """{"characters": [{"name": "세린", "images": [{"objectKey": "${storyCharacterKey(story)}", "imageName": "세린_웃음"}]}]}""",
        )
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.characters.length()").isEqualTo(1)
            .jsonPath("$.characters[0].name").isEqualTo("세린")
            .jsonPath("$.characters[0].images[0].imageName").isEqualTo("세린_웃음")

        val character = storyCharacterRepository.findAll().single()
        assertEquals("세린", character.name)
        assertEquals("세린_웃음", storyCharacterImageRepository.findAll().single().imageName)
    }

    @Test
    fun `PATCH로 인물 이름을 바꿔도 같은 행의 소개를 유지한다`() {
        val user = owner()
        val story = seedStory(userId = user.id)
        val character = storyCharacterRepository.save(
            StoryCharacter(story = story, name = "세린", description = "왕국을 지키는 기사"),
        )

        patchCharacters(story, user, """{"characters":[{"id":"${character.publicId}","name":"루아"}]}""")
            .expectStatus().isOk.expectBody()
            .jsonPath("$.characters[0].description").isEqualTo("왕국을 지키는 기사")

        val saved = storyCharacterRepository.findAll().single()
        assertEquals(character.id, saved.id)
        assertEquals("루아", saved.name)
        assertEquals("왕국을 지키는 기사", saved.description)
        restTestClient.get().uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", "Bearer ${tokenFor(user)}")
            .exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.characters[0].name").isEqualTo("루아")
            .jsonPath("$.characters[0].description").isEqualTo("왕국을 지키는 기사")
    }

    @Test
    fun `인물 이름을 바꾸면 이미지 이름 접두도 함께 바뀐다`() {
        // 이미지 이름이 `{인물이름}_{접미}` 규칙이라 개명만 하면 기존 이미지가 규칙 위반으로 남는다.
        val user = owner()
        val story = seedStory(userId = user.id)
        val character = seedCharacter(story, "세린")
        seedImage(character, "세린_웃음")

        patchCharacters(story, user, """{"characters": [{"id": "${character.publicId}", "name": "루아"}]}""")
            .expectStatus().isOk

        assertEquals("루아", storyCharacterRepository.findAll().single().name)
        val image = storyCharacterImageRepository.findAll().single()
        assertEquals("루아_웃음", image.imageName)
    }

    @Test
    fun `images를 생략하면 기존 이미지를 유지한다`() {
        val user = owner()
        val story = seedStory(userId = user.id)
        val character = seedCharacter(story, "세린")
        seedImage(character, "세린_웃음")
        seedImage(character, "세린_분노", sortOrder = 1)

        patchCharacters(story, user, """{"characters": [{"id": "${character.publicId}", "name": "세린"}]}""")
            .expectStatus().isOk

        assertEquals(2, storyCharacterImageRepository.findAll().size)
    }

    @Test
    fun `기존 이미지는 id로 유지하고 새 이미지는 objectKey로 추가하며 빠진 것은 삭제된다`() {
        val user = owner()
        val story = seedStory(userId = user.id)
        val character = seedCharacter(story, "세린")
        val kept = seedImage(character, "세린_웃음")
        seedImage(character, "세린_분노", sortOrder = 1)

        patchCharacters(
            story,
            user,
            """{"characters": [{"id": "${character.publicId}", "name": "세린", "images": [""" +
                """{"id": "${kept.publicId}"},""" +
                """{"objectKey": "${storyCharacterKey(story)}", "imageName": "세린_슬픔"}]}]}""",
        ).expectStatus().isOk

        val names = storyCharacterImageRepository.findAll().map { it.imageName }.toSet()
        assertEquals(setOf("세린_웃음", "세린_슬픔"), names)
    }

    @Test
    fun `인물 이름을 서로 맞바꿔도 저장된다`() {
        // 최종 이름은 서로 다르지만 순차 갱신 중간 상태가 (story_id, name) 유니크와 충돌한다(Codex P2).
        val user = owner()
        val story = seedStory(userId = user.id)
        val serin = seedCharacter(story, "세린")
        val rua = seedCharacter(story, "루아")

        patchCharacters(
            story,
            user,
            """{"characters": [{"id": "${serin.publicId}", "name": "루아"}, {"id": "${rua.publicId}", "name": "세린"}]}""",
        ).expectStatus().isOk

        val byPublicId = storyCharacterRepository.findAll().associateBy { it.publicId }
        assertEquals("루아", byPublicId.getValue(serin.publicId).name)
        assertEquals("세린", byPublicId.getValue(rua.publicId).name)
    }

    @Test
    fun `같은 인물의 이미지 이름을 서로 맞바꿔도 저장된다`() {
        val user = owner()
        val story = seedStory(userId = user.id)
        val character = seedCharacter(story, "세린")
        val smile = seedImage(character, "세린_웃음")
        val anger = seedImage(character, "세린_분노", sortOrder = 1)

        patchCharacters(
            story,
            user,
            """{"characters": [{"id": "${character.publicId}", "name": "세린", "images": [""" +
                """{"id": "${smile.publicId}", "imageName": "세린_분노"},""" +
                """{"id": "${anger.publicId}", "imageName": "세린_웃음"}]}]}""",
        ).expectStatus().isOk

        val byPublicId = storyCharacterImageRepository.findAll().associateBy { it.publicId }
        assertEquals("세린_분노", byPublicId.getValue(smile.publicId).imageName)
        assertEquals("세린_웃음", byPublicId.getValue(anger.publicId).imageName)
    }

    @Test
    fun `개명으로 이미지 이름이 120자를 넘으면 400이다`() {
        // 인물 100자 + `_` + 접미 20자 = 121자. 요청 DTO는 보낸 이름만 재므로 자동 생성된 이름은
        // 여기서 걸러야 insert 500이 안 난다(Codex P2).
        val user = owner()
        val story = seedStory(userId = user.id)
        val character = seedCharacter(story, "세린")
        seedImage(character, "세린_" + "가".repeat(20))
        val longName = "린".repeat(100)

        patchCharacters(story, user, """{"characters": [{"id": "${character.publicId}", "name": "$longName"}]}""")
            .expectStatus().isBadRequest

        assertEquals("세린", storyCharacterRepository.findAll().single().name)
    }

    @Test
    fun `기존 이미지 ID가 있는 게스트 스토리도 미인증 수정은 401이다`() {
        val story = seedStory(userId = null)
        val character = seedCharacter(story, "세린")
        val image = seedImage(character, "세린_기본")
        restTestClient.patch().uri("/api/v1/stories/${story.publicId}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"characters":[{"id":"${character.publicId}","name":"세린","images":[{"id":"${image.publicId}"}]}]}""")
            .exchange().expectStatus().isUnauthorized
    }

    @Test
    fun `임시 이름과 같은 이름을 쓰는 인물이 있어도 개명이 된다`() {
        // 임시값이 예측 가능하면(공개 식별자 등) 사용자가 그 이름을 미리 지어 두고 유니크 충돌을 만들 수 있다.
        val user = owner()
        val story = seedStory(userId = user.id)
        val serin = seedCharacter(story, "세린")
        // 이 인물은 요청에 그대로 남아 삭제되지 않는다 — 옛 임시값(`#{개명 대상 publicId}`)과 정면으로 부딪힌다.
        val decoy = seedCharacter(story, "#${serin.publicId}")

        patchCharacters(
            story,
            user,
            """{"characters": [{"id": "${serin.publicId}", "name": "루아"}, {"id": "${decoy.publicId}", "name": "#${serin.publicId}"}]}""",
        ).expectStatus().isOk

        assertEquals(setOf("루아", "#${serin.publicId}"), storyCharacterRepository.findAll().map { it.name }.toSet())
    }

    @Test
    fun `인물 이미지가 없는 옛 스냅샷도 비공개 전환 직전에 다시 캡처된다`() {
        // 이 릴리스 전에 만들어진 스냅샷 JSON에는 characterImages가 없다. 전환 뒤 refresh는 no-op이라
        // 그대로 굳으면 기존 독자의 인물 재료가 통째로 빈다(Codex P2).
        val user = owner()
        val story = seedStory(userId = user.id)
        story.status = StoryStatus.PUBLISHED
        story.visibility = StoryVisibility.PUBLIC
        storyRepository.save(story)
        val character = seedCharacter(story, "세린")
        seedImage(character, "세린_웃음")
        // 옛 스냅샷: 인물 이미지 필드가 비어 있다.
        snapshotRepository.save(
            StoryPublicSnapshotRow(storyId = story.id, snapshot = StoryPublicSnapshot(title = story.title)),
        )

        patchCharacters(story, user, """{"visibility": "PRIVATE"}""").expectStatus().isOk

        val snapshot = snapshotRepository.findById(story.id).orElseThrow().snapshot
        assertEquals(listOf("세린_웃음"), snapshot.characterImages.map { it.imageName })
    }

    @Test
    fun `요청에서 빠진 인물은 이미지와 함께 삭제된다`() {
        val user = owner()
        val story = seedStory(userId = user.id)
        val serin = seedCharacter(story, "세린")
        seedImage(serin, "세린_웃음")
        val rua = seedCharacter(story, "루아")
        seedImage(rua, "루아_기본")

        patchCharacters(story, user, """{"characters": [{"id": "${serin.publicId}", "name": "세린"}]}""")
            .expectStatus().isOk

        assertEquals(listOf("세린"), storyCharacterRepository.findAll().map { it.name })
        assertEquals(listOf("세린_웃음"), storyCharacterImageRepository.findAll().map { it.imageName })
    }

    @Test
    fun `빈 배열을 보내면 인물이 모두 삭제된다`() {
        val user = owner()
        val story = seedStory(userId = user.id)
        seedImage(seedCharacter(story, "세린"), "세린_웃음")

        patchCharacters(story, user, """{"characters": []}""").expectStatus().isOk

        assertEquals(0, storyCharacterRepository.findAll().size)
        assertEquals(0, storyCharacterImageRepository.findAll().size)
    }

    @Test
    fun `등록 전 draft 키로 올린 이미지도 수정에서 연결된다`() {
        // 웹이 제작·수정 화면에서 같은 업로드 컴포넌트를 쓰면 draft 키가 올 수 있다. 내가 올린 것이면 통과시킨다.
        val user = owner()
        val story = seedStory(userId = user.id)

        patchCharacters(
            story,
            user,
            """{"characters": [{"name": "세린", "images": [{"objectKey": "${draftCharacterKey(user)}", "imageName": "세린_웃음"}]}]}""",
        ).expectStatus().isOk

        assertEquals("세린_웃음", storyCharacterImageRepository.findAll().single().imageName)
    }

    @Test
    fun `타 스토리의 인물 id를 지목하면 400이다`() {
        val user = owner()
        val story = seedStory(userId = user.id)
        val otherStory = seedStory(userId = user.id)
        val foreign = seedCharacter(otherStory, "남의인물")

        patchCharacters(story, user, """{"characters": [{"id": "${foreign.publicId}", "name": "세린"}]}""")
            .expectStatus().isBadRequest

        assertEquals("남의인물", storyCharacterRepository.findAll().single().name)
    }

    @Test
    fun `요청 내 인물 id가 중복되면 400이다`() {
        val user = owner()
        val story = seedStory(userId = user.id)
        val character = seedCharacter(story, "세린")

        patchCharacters(
            story,
            user,
            """{"characters": [{"id": "${character.publicId}", "name": "세린"}, {"id": "${character.publicId}", "name": "루아"}]}""",
        ).expectStatus().isBadRequest
    }

    @Test
    fun `인물 이름이 겹치면 400이다`() {
        val user = owner()
        val story = seedStory(userId = user.id)

        patchCharacters(story, user, """{"characters": [{"name": "세린"}, {"name": "세린"}]}""")
            .expectStatus().isBadRequest

        assertEquals(0, storyCharacterRepository.findAll().size)
    }

    @Test
    fun `이미지 항목에 id와 objectKey를 함께 보내면 400이다`() {
        val user = owner()
        val story = seedStory(userId = user.id)
        val character = seedCharacter(story, "세린")
        val image = seedImage(character, "세린_웃음")

        patchCharacters(
            story,
            user,
            """{"characters": [{"id": "${character.publicId}", "name": "세린", "images": [""" +
                """{"id": "${image.publicId}", "objectKey": "${storyCharacterKey(story)}", "imageName": "세린_웃음"}]}]}""",
        ).expectStatus().isBadRequest
    }

    @Test
    fun `인물당 10장을 넘기면 400이다`() {
        val user = owner()
        val story = seedStory(userId = user.id)
        val images = (1..11).joinToString(",") {
            """{"objectKey": "${storyCharacterKey(story)}", "imageName": "세린_표정$it"}"""
        }

        patchCharacters(story, user, """{"characters": [{"name": "세린", "images": [$images]}]}""")
            .expectStatus().isBadRequest

        assertEquals(0, storyCharacterImageRepository.findAll().size)
    }

    @Test
    fun `게스트 스토리에 이미지를 붙이면 401이다`() {
        val story = seedStory(userId = null)
        restTestClient.patch().uri("/api/v1/stories/${story.publicId}")
            .contentType(MediaType.APPLICATION_JSON).body("""{"thumbnailObjectKey":"thumbnails/uploaded/drafts/unknown/cover.webp"}""")
            .exchange().expectStatus().isUnauthorized
    }

}
