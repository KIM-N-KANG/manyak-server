package com.knk.manyak.chat.controller

import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.chat.dto.CreateChatResponse
import com.knk.manyak.chat.dto.ChatStatus
import com.knk.manyak.chat.repository.StoryMessageRepository
import com.knk.manyak.chat.repository.StoryChatRepository
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.dto.StoryStatus
import com.knk.manyak.story.entity.StoryStartSetting
import com.knk.manyak.story.entity.StorySuggestedInput
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.story.repository.StoryStartSettingRepository
import com.knk.manyak.story.repository.StorySuggestedInputRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import java.time.Instant

/**
 * 채팅 생성 통합 검증.
 *
 * 아래 "읽기 게이트" 섹션이 `ChatService.createChat`의 `Story.isReadableBy` 게이트를 고정한다(KNK-1145).
 * 이 게이트가 느슨해지면 타인의 비공개 초안이 채팅 생성 경로로 유출되므로, 티켓의 다섯 경우를 각각 붙잡는다.
 * (1) 타인의 공개 스토리 201 = `회원이 공개 발행된 타인 스토리로 채팅을 생성하면 201이다`,
 * (2) 타인의 비공개·초안 404 = 아래 PRIVATE·DRAFT 두 건,
 * (3) 삭제된 스토리 404 = `소프트 삭제된 스토리로 채팅을 생성하면 404로 응답한다 (KNK-257)`,
 * (4) 소유자 없는 스토리에 회원 요청은 발행 공개이면 201과 회원 소유 채팅, 그 밖에는 403,
 * (5) 비로그인 사용자의 공개 스토리 채팅 생성 = 아래 비로그인 201 한 건.
 */
class ChatCreateControllerIntegrationTests : IntegrationTest() {

    @Autowired
    private lateinit var restTestClient: RestTestClient

    @Autowired
    private lateinit var storyRepository: StoryRepository

    @Autowired
    private lateinit var storyStartSettingRepository: StoryStartSettingRepository

    @Autowired
    private lateinit var storySuggestedInputRepository: StorySuggestedInputRepository

    @Autowired
    private lateinit var storyChatRepository: StoryChatRepository

    @Autowired
    private lateinit var storyMessageRepository: StoryMessageRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var jwtTokenProvider: JwtTokenProvider

    @Autowired
    private lateinit var databaseCleaner: DatabaseCleaner

    @BeforeEach
    fun setUp() {
        databaseCleaner.cleanAll()
    }

    @Autowired private lateinit var models: com.knk.manyak.chat.repository.ChatModelRepository

    @Test
    fun `출력 분량은 기본 false이고 부분 변경과 모델 기존 요청을 지원한다`() {
        val story = storyRepository.save(Story(title = "출력 분량"))
        val chatId = restTestClient.post().uri("/api/v1/chats")
            .contentType(MediaType.APPLICATION_JSON).body("""{"storyId":"${story.publicId}"}""")
            .exchange().expectStatus().isCreated.expectBody()
            .jsonPath("$.longResponse").isEqualTo(false)
            .returnResult().responseBody!!.let { tools.jackson.databind.ObjectMapper().readTree(it)["id"].asText() }
        val before = storyChatRepository.findByPublicIdAndDeletedAtIsNull(java.util.UUID.fromString(chatId))!!.updatedAt
        restTestClient.get().uri("/api/v1/chats/$chatId").exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.longResponse").isEqualTo(false)
        val newer = storyChatRepository.save(com.knk.manyak.chat.entity.StoryChat(storyId = story.id))
        fun batch() = restTestClient.post().uri("/api/v1/chats/batch").contentType(MediaType.APPLICATION_JSON)
            .body("""{"chatIds":["$chatId","${newer.publicId}"]}""")
            .exchange().expectStatus().isOk.expectBody().returnResult().responseBody!!
            .let { tools.jackson.databind.ObjectMapper().readTree(it) }
        val listBefore = batch()
        for ((body, model, longResponse) in listOf(
            Triple("""{"longResponse":true}""", "AURORA", true),
            Triple("""{"model":"LITE"}""", "LITE", true),
            Triple("""{"model":"AURORA","longResponse":false}""", "AURORA", false),
            Triple("""{"longResponse":false}""", "AURORA", false),
        )) {
            restTestClient.patch().uri("/api/v1/chats/$chatId").contentType(MediaType.APPLICATION_JSON).body(body)
                .exchange().expectStatus().isOk.expectBody()
                .jsonPath("$.model").isEqualTo(model).jsonPath("$.longResponse").isEqualTo(longResponse)
            restTestClient.get().uri("/api/v1/chats/$chatId").exchange().expectStatus().isOk.expectBody()
                .jsonPath("$.model").isEqualTo(model).jsonPath("$.longResponse").isEqualTo(longResponse)
        }
        assertThat(storyChatRepository.findByPublicIdAndDeletedAtIsNull(java.util.UUID.fromString(chatId))!!.updatedAt).isEqualTo(before)
        assertThat(batch()).isEqualTo(listBefore)
        for (body in listOf("{}", """{"model":null}""", """{"longResponse":null}""",
            """{"model":"LITE","longResponse":null}""", """{"model":null,"longResponse":true}""")) {
            restTestClient.patch().uri("/api/v1/chats/$chatId").contentType(MediaType.APPLICATION_JSON).body(body)
                .exchange().expectStatus().isBadRequest
        }
    }

    @Test
    fun `출력 분량만 변경해도 응답은 유효 모델이고 비활성 저장 모델은 유지한다`() {
        val story = storyRepository.save(Story(title = "비활성 모델 출력 분량"))
        val chat = storyChatRepository.save(com.knk.manyak.chat.entity.StoryChat(storyId = story.id))
        models.save(models.findById("LITE").orElseThrow().apply { isActive = false })
        restTestClient.patch().uri("/api/v1/chats/${chat.publicId}")
            .contentType(MediaType.APPLICATION_JSON).body("""{"longResponse":true}""")
            .exchange().expectStatus().isOk.expectBody().jsonPath("$.model").isEqualTo("AURORA")
            .jsonPath("$.longResponse").isEqualTo(true)
        assertThat(storyChatRepository.findById(chat.id).orElseThrow().modelCode).isEqualTo("LITE")
    }

    @Test
    fun `회원 출력 분량 변경은 소유권과 정지 상태를 검사한다`() {
        val owner = userRepository.save(User(nickname = "설정소유자", status = UserStatus.ACTIVE))
        val other = userRepository.save(User(nickname = "다른회원", status = UserStatus.ACTIVE))
        val story = storyRepository.save(Story(title = "설정 권한"))
        val chat = storyChatRepository.save(com.knk.manyak.chat.entity.StoryChat(storyId = story.id, userId = owner.id))
        for (member in listOf(owner, other)) {
            val response = restTestClient.patch().uri("/api/v1/chats/${chat.publicId}")
                .header("Authorization", "Bearer ${jwtTokenProvider.issueAccessToken(member.publicId)}")
                .contentType(MediaType.APPLICATION_JSON).body("""{"longResponse":true}""").exchange()
            if (member.id == owner.id) response.expectStatus().isOk else response.expectStatus().isForbidden
        }
        restTestClient.patch().uri("/api/v1/chats/${chat.publicId}")
            .contentType(MediaType.APPLICATION_JSON).body("""{"longResponse":true}""")
            .exchange().expectStatus().isForbidden
        userRepository.save(owner.apply { status = UserStatus.SUSPENDED })
        restTestClient.patch().uri("/api/v1/chats/${chat.publicId}")
            .header("Authorization", "Bearer ${jwtTokenProvider.issueAccessToken(owner.publicId)}")
            .contentType(MediaType.APPLICATION_JSON).body("""{"longResponse":false}""")
            .exchange().expectStatus().isForbidden
    }

    @Test
    fun `동시 설정 변경은 각각 보낸 컬럼을 보존한다`() {
        val story = storyRepository.save(Story(title = "동시 설정"))
        // 시계 정밀도와 무관하게 나노초를 넣어 DB의 마이크로초 저장 정밀도 차이를 재현한다.
        val chat = storyChatRepository.save(com.knk.manyak.chat.entity.StoryChat(
            storyId = story.id, modelCode = "AURORA", updatedAt = Instant.parse("2026-10-23T00:00:00.123456789Z"),
        ))
        val before = storyChatRepository.findById(chat.id).orElseThrow().updatedAt
        val start = java.util.concurrent.CountDownLatch(1)
        val tasks = listOf("""{"model":"LITE"}""", """{"longResponse":true}""").map { body ->
            java.util.concurrent.CompletableFuture.runAsync {
                check(start.await(5, java.util.concurrent.TimeUnit.SECONDS))
                restTestClient.patch().uri("/api/v1/chats/${chat.publicId}")
                    .contentType(MediaType.APPLICATION_JSON).body(body).exchange().expectStatus().isOk
            }
        }
        start.countDown()
        tasks.forEach { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }
        restTestClient.get().uri("/api/v1/chats/${chat.publicId}").exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.model").isEqualTo("LITE").jsonPath("$.longResponse").isEqualTo(true)
        assertThat(storyChatRepository.findById(chat.id).orElseThrow().updatedAt).isEqualTo(before)
    }

    @Test
    fun `비활성 모델은 목록에서 제외하고 상세는 기본 모델로 대체하되 저장 모델은 유지한다`() {
        val story = storyRepository.save(Story(title = "비활성 모델"))
        val chat = storyChatRepository.save(com.knk.manyak.chat.entity.StoryChat(storyId = story.id))
        models.save(models.findById("LITE").orElseThrow().apply { isActive = false })
        restTestClient.get().uri("/api/v1/chats/models").exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.length()").isEqualTo(1).jsonPath("$[0].code").isEqualTo("AURORA")
        restTestClient.get().uri("/api/v1/chats/${chat.publicId}").exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.model").isEqualTo("AURORA")
        assertThat(storyChatRepository.findById(chat.id).orElseThrow().modelCode).isEqualTo("LITE")
        restTestClient.patch().uri("/api/v1/chats/${chat.publicId}")
            .contentType(MediaType.APPLICATION_JSON).body("""{"model":"LITE"}""")
            .exchange().expectStatus().isBadRequest
    }

    @Test
    fun `모델 변경은 익명의 회원 채팅 접근과 회원의 게스트 채팅 접근을 거절한다`() {
        val member = userRepository.save(User(nickname = "모델소유자", status = UserStatus.ACTIVE))
        val story = storyRepository.save(Story(title = "모델 소유권"))
        val owned = storyChatRepository.save(com.knk.manyak.chat.entity.StoryChat(storyId = story.id, userId = member.id))
        val guest = storyChatRepository.save(com.knk.manyak.chat.entity.StoryChat(storyId = story.id))
        restTestClient.patch().uri("/api/v1/chats/${owned.publicId}")
            .contentType(MediaType.APPLICATION_JSON).body("""{"model":"LITE"}""")
            .exchange().expectStatus().isForbidden
        restTestClient.patch().uri("/api/v1/chats/${guest.publicId}")
            .header("Authorization", "Bearer ${jwtTokenProvider.issueAccessToken(member.publicId)}")
            .contentType(MediaType.APPLICATION_JSON).body("""{"model":"LITE"}""")
            .exchange().expectStatus().isForbidden
        restTestClient.patch().uri("/api/v1/chats/invalid-id")
            .contentType(MediaType.APPLICATION_JSON).body("""{"model":"LITE"}""")
            .exchange().expectStatus().isNotFound
    }

    @Test
    fun `모델 목록은 익명에게 활성 모델과 기본 모델을 제공한다`() {
        restTestClient.get().uri("/api/v1/chats/models").exchange()
            .expectStatus().isOk.expectBody()
            .jsonPath("$[0].code").isEqualTo("LITE")
            .jsonPath("$[0].turnCost").isEqualTo(20)
            .jsonPath("$[1].code").isEqualTo("AURORA")
            .jsonPath("$[1].isDefault").isEqualTo(true)
    }

    @Test
    fun `새 채팅 기본 모델을 변경하면 상세에도 반영하고 잘못된 코드는 거절한다`() {
        val story = storyRepository.save(Story(title = "모델 선택"))
        val chatId = restTestClient.post().uri("/api/v1/chats")
            .contentType(MediaType.APPLICATION_JSON).body("""{"storyId":"${story.publicId}"}""")
            .exchange().expectStatus().isCreated.expectBody()
            .jsonPath("$.model").isEqualTo("AURORA")
            .returnResult().responseBody!!.let { tools.jackson.databind.ObjectMapper().readTree(it)["id"].asText() }
        restTestClient.patch().uri("/api/v1/chats/$chatId")
            .contentType(MediaType.APPLICATION_JSON).body("""{"model":"LITE"}""")
            .exchange().expectStatus().isOk.expectBody().jsonPath("$.model").isEqualTo("LITE")
        restTestClient.get().uri("/api/v1/chats/$chatId").exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.model").isEqualTo("LITE")
        for (body in listOf("{}", """{"model":""}""", """{"model":"UNKNOWN"}""")) {
            restTestClient.patch().uri("/api/v1/chats/$chatId")
                .contentType(MediaType.APPLICATION_JSON).body(body).exchange().expectStatus().isBadRequest
        }
    }

    @Test
    fun `채팅을 생성하면 201과 함께 ACTIVE 플레이 세션이 만들어진다`() {
        val story = storyRepository.save(
            Story(
                title = "호아킨 아카데미의 무속성 신입생",
                oneLineIntro = "속성을 잃은 신입생의 첫날.",
                description = "마법 아카데미 입학 적성 검사 이야기.",
                genre = "판타지",
            ),
        )
        val startSetting = storyStartSettingRepository.save(
            StoryStartSetting(
                story = story,
                name = "입학 적성 검사",
                prologue = "마법 세계에서 당신은 호아킨 아카데미의 1학년으로 입학했다.",
                startSituation = "적성 검사 직전의 검사장.",
            ),
        )
        // 추천 입력은 input_order로 순서가 정해지며, 응답도 그 순서를 보존해야 한다.
        storySuggestedInputRepository.save(
            StorySuggestedInput(startSetting = startSetting, inputText = "마법수정에 손을 올린다.", inputOrder = 2),
        )
        storySuggestedInputRepository.save(
            StorySuggestedInput(startSetting = startSetting, inputText = "검사장을 둘러본다.", inputOrder = 1),
        )

        val response = restTestClient.post()
            .uri("/api/v1/chats")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}"}""")
            .exchange()
            .expectStatus().isCreated
            .expectBody(CreateChatResponse::class.java)
            .returnResult()
            .responseBody!!

        // 응답 storyId는 순차 PK가 아니라 스토리 공개 식별자(public_id)다.
        assertThat(response.storyId).isEqualTo(story.publicId.toString())
        assertThat(response.prologue).isEqualTo("마법 세계에서 당신은 호아킨 아카데미의 1학년으로 입학했다.")
        assertThat(response.suggestedInputs).containsExactly("검사장을 둘러본다.", "마법수정에 손을 올린다.")
        assertThat(response.createdAt).isNotNull()

        val sessions = storyChatRepository.findAll()
        assertThat(sessions).hasSize(1)
        val session = sessions.first()
        // 응답 id는 순차 PK가 아니라 추측 불가능한 공개 식별자(publicId)다 (IDOR 방지)
        assertThat(response.id).isEqualTo(session.publicId.toString())
        assertThat(response.id).isNotEqualTo(session.id.toString())
        // 세션의 내부 FK(storyId)는 스토리 내부 PK로 저장된다.
        assertThat(session.storyId).isEqualTo(story.id)
        assertThat(session.startSettingId).isEqualTo(startSetting.id)
        assertThat(session.status).isEqualTo(ChatStatus.ACTIVE)
        assertThat(session.userId).isNull()

        // 오프닝 메시지는 저장하지 않는다 (prologue는 start_setting이 단일 출처)
        assertThat(storyMessageRepository.count()).isZero()
    }

    @Test
    fun `시작 설정이 없는 스토리도 빈 프롤로그와 빈 추천 입력으로 채팅이 생성된다`() {
        val story = storyRepository.save(
            Story(title = "설정 미완 스토리"),
        )

        restTestClient.post()
            .uri("/api/v1/chats")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}"}""")
            .exchange()
            .expectStatus().isCreated
            .expectBody()
            .jsonPath("$.storyId").isEqualTo(story.publicId.toString())
            .jsonPath("$.prologue").isEqualTo("")
            .jsonPath("$.suggestedInputs").isArray()
            .jsonPath("$.suggestedInputs").isEmpty()

        val session = storyChatRepository.findAll().first()
        assertThat(session.startSettingId).isNull()
    }

    @Test
    fun `시작 설정은 있으나 추천 입력이 없으면 빈 추천 입력으로 채팅이 생성된다`() {
        val story = storyRepository.save(
            Story(title = "추천 입력 미등록 스토리"),
        )
        storyStartSettingRepository.save(
            StoryStartSetting(
                story = story,
                name = "시작 장면",
                prologue = "이야기가 시작된다.",
                startSituation = "막이 오른다.",
            ),
        )

        val response = restTestClient.post()
            .uri("/api/v1/chats")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}"}""")
            .exchange()
            .expectStatus().isCreated
            .expectBody(CreateChatResponse::class.java)
            .returnResult()
            .responseBody!!

        assertThat(response.prologue).isEqualTo("이야기가 시작된다.")
        assertThat(response.suggestedInputs).isEmpty()
    }

    @Test
    fun `startSettingId를 지정하면 그 시작 설정으로 채팅이 시작된다`() {
        // 시작 설정 복수화(KNK-515): 첫 시작 설정이 기본이지만, startSettingId를 주면 그 시작 설정으로 시작한다.
        val story = storyRepository.save(Story(title = "복수 시작 설정", genre = "판타지"))
        storyStartSettingRepository.save(
            StoryStartSetting(story = story, name = "첫 시작", prologue = "첫 프롤로그", startSituation = "첫 상황"),
        )
        val second = storyStartSettingRepository.save(
            StoryStartSetting(story = story, name = "둘째 시작", prologue = "둘째 프롤로그", startSituation = "둘째 상황"),
        )
        storySuggestedInputRepository.save(
            StorySuggestedInput(startSetting = second, inputText = "둘째의 추천", inputOrder = 1),
        )

        val response = restTestClient.post()
            .uri("/api/v1/chats")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}","startSettingId":"${second.publicId}"}""")
            .exchange()
            .expectStatus().isCreated
            .expectBody(CreateChatResponse::class.java)
            .returnResult()
            .responseBody!!

        assertThat(response.prologue).isEqualTo("둘째 프롤로그")
        assertThat(response.suggestedInputs).containsExactly("둘째의 추천")
        assertThat(storyChatRepository.findAll().single().startSettingId).isEqualTo(second.id)
    }

    @Test
    fun `이 스토리에 속하지 않는 startSettingId로 채팅을 생성하면 404다`() {
        // 조용한 폴백 금지(KNK-515): 지정한 시작 설정이 이 스토리 소속이 아니면 404다.
        val story = storyRepository.save(Story(title = "스토리 A"))
        storyStartSettingRepository.save(StoryStartSetting(story = story, name = "A의 시작"))
        val otherStory = storyRepository.save(Story(title = "스토리 B"))
        val foreign = storyStartSettingRepository.save(StoryStartSetting(story = otherStory, name = "B의 시작"))

        restTestClient.post()
            .uri("/api/v1/chats")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}","startSettingId":"${foreign.publicId}"}""")
            .exchange()
            .expectStatus().isNotFound
            .expectBody()
            .jsonPath("$.message").isEqualTo("시작 설정을 찾을 수 없습니다.")

        assertThat(storyChatRepository.count()).isZero()
    }

    @Test
    fun `존재하지 않는 스토리로 채팅을 생성하면 404로 응답한다`() {
        val missing = java.util.UUID.randomUUID()
        restTestClient.post()
            .uri("/api/v1/chats")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"$missing"}""")
            .exchange()
            .expectStatus().isNotFound
            .expectBody()
            .jsonPath("$.status").isEqualTo(404)
            .jsonPath("$.message").isEqualTo("스토리를 찾을 수 없습니다.")
            .jsonPath("$.path").isEqualTo("/api/v1/chats")

        assertThat(storyChatRepository.count()).isZero()
    }

    @Test
    fun `순차 정수나 비-UUID storyId로 채팅을 생성하면 404로 통일된다 (IDOR 차단)`() {
        // 스토리 식별자는 공개 UUID이므로 순차 정수를 추측해도 채팅을 시작할 수 없다.
        val story = storyRepository.save(Story(title = "공개 식별자만 노출하는 스토리"))

        restTestClient.post()
            .uri("/api/v1/chats")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.id}"}""")
            .exchange()
            .expectStatus().isNotFound
            .expectBody()
            .jsonPath("$.message").isEqualTo("스토리를 찾을 수 없습니다.")

        assertThat(storyChatRepository.count()).isZero()
    }

    @Test
    fun `소프트 삭제된 스토리로 채팅을 생성하면 404로 응답한다 (KNK-257)`() {
        val story = storyRepository.save(Story(title = "삭제될 스토리"))
        // 소프트 삭제 후에도 시작 설정(자식 행)은 보존된다. 그럼에도 채팅 생성은 거부되어야 한다.
        storyStartSettingRepository.save(
            StoryStartSetting(story = story, name = "시작 장면", prologue = "이야기가 시작된다."),
        )
        story.deletedAt = Instant.now()
        storyRepository.save(story)

        restTestClient.post()
            .uri("/api/v1/chats")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}"}""")
            .exchange()
            .expectStatus().isNotFound
            .expectBody()
            .jsonPath("$.message").isEqualTo("스토리를 찾을 수 없습니다.")

        assertThat(storyChatRepository.count()).isZero()
    }

    @Test
    fun `정지 회원이 채팅을 생성하면 403이고 채팅이 저장되지 않는다`() {
        val member = userRepository.save(User(nickname = "정지 회원", status = UserStatus.SUSPENDED))
        val story = storyRepository.save(Story(title = "내 스토리", userId = member.id))

        restTestClient.post()
            .uri("/api/v1/chats")
            .header("Authorization", "Bearer ${jwtTokenProvider.issueAccessToken(member.publicId)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}"}""")
            .exchange()
            .expectStatus().isForbidden
            .expectBody()
            .jsonPath("$.message").isEqualTo("정지된 계정입니다.")

        assertThat(storyChatRepository.count()).isZero()
    }

    @Test
    fun `정지 회원이 personaId를 보내면 페르소나 조회보다 먼저 403으로 차단된다`() {
        val member = userRepository.save(User(nickname = "정지 회원", status = UserStatus.SUSPENDED))
        val story = storyRepository.save(Story(title = "내 스토리", userId = member.id))
        // 존재하지 않는 페르소나의 404보다 정지 계정의 403이 우선해야 한다.
        val personaId = java.util.UUID.randomUUID()

        restTestClient.post()
            .uri("/api/v1/chats")
            .header("Authorization", "Bearer ${jwtTokenProvider.issueAccessToken(member.publicId)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}","personaId":"$personaId"}""")
            .exchange()
            .expectStatus().isForbidden
            .expectBody()
            .jsonPath("$.message").isEqualTo("정지된 계정입니다.")

        assertThat(storyChatRepository.count()).isZero()
    }

    // ---- 소유권 게이트(§4-5, KNK-480): 회원-게스트 교차 접근 ----

    @Test
    fun `회원이 발행 공개된 소유자 없는 스토리로 채팅을 생성하면 201이고 회원 소유다`() {
        val member = saveUser("회원")
        val story = storyRepository.save(
            Story(title = "게스트 공개 스토리", status = StoryStatus.PUBLISHED, visibility = StoryVisibility.PUBLIC),
        )

        val response = restTestClient.post()
            .uri("/api/v1/chats")
            .header("Authorization", "Bearer ${jwtTokenProvider.issueAccessToken(member.publicId)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}"}""")
            .exchange()
            .expectStatus().isCreated
            .expectBody(CreateChatResponse::class.java)
            .returnResult().responseBody!!

        val chat = storyChatRepository.findAll().single()
        assertThat(chat.publicId.toString()).isEqualTo(response.id)
        assertThat(chat.userId).isEqualTo(member.id)
        assertThat(chat.storyId).isEqualTo(story.id)
    }

    @Test
    fun `회원이 공개가 아니거나 발행 상태가 아닌 소유자 없는 스토리로 채팅을 생성하면 404다`() {
        // 공개가 아닌 게스트 스토리는 누구도 읽지 못한다(KNK-2502, STORY 5-1-2). 존재를 드러내지 않도록 404다.
        val member = saveUser("회원")
        for (status in StoryStatus.entries) {
            for (visibility in StoryVisibility.entries) {
                if (status == StoryStatus.PUBLISHED && visibility == StoryVisibility.PUBLIC) continue
                val story = storyRepository.save(
                    Story(title = "게스트 제한 스토리", status = status, visibility = visibility),
                )

                restTestClient.post()
                    .uri("/api/v1/chats")
                    .header("Authorization", "Bearer ${jwtTokenProvider.issueAccessToken(member.publicId)}")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("""{"storyId":"${story.publicId}"}""")
                    .exchange()
                    .expectStatus().isNotFound

                assertThat(storyChatRepository.count()).isZero()
            }
        }
    }

    @Test
    fun `익명이 발행 공개된 소유자 없는 스토리로 채팅을 생성하면 201이고 소유자는 null이다`() {
        val story = storyRepository.save(
            Story(title = "게스트 스토리", status = StoryStatus.PUBLISHED, visibility = StoryVisibility.PUBLIC),
        )

        val response = restTestClient.post()
            .uri("/api/v1/chats")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}"}""")
            .exchange()
            .expectStatus().isCreated
            .expectBody(CreateChatResponse::class.java)
            .returnResult().responseBody!!

        val chat = storyChatRepository.findAll().single { it.publicId.toString() == response.id }
        assertThat(chat.userId).isNull()
        assertThat(chat.storyId).isEqualTo(story.id)
    }

    @Test
    fun `익명이 공개가 아니거나 발행 상태가 아닌 소유자 없는 스토리로 채팅을 생성하면 404다`() {
        // 게스트 본인도 서버가 식별하지 못하므로 익명 요청도 막는다(KNK-2502). 이관 뒤 소유자로 시작한다.
        for (status in StoryStatus.entries) {
            for (visibility in StoryVisibility.entries) {
                if (status == StoryStatus.PUBLISHED && visibility == StoryVisibility.PUBLIC) continue
                val story = storyRepository.save(
                    Story(title = "게스트 스토리", status = status, visibility = visibility),
                )

                restTestClient.post()
                    .uri("/api/v1/chats")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("""{"storyId":"${story.publicId}"}""")
                    .exchange()
                    .expectStatus().isNotFound
            }
        }
        assertThat(storyChatRepository.count()).isZero()
    }

    @Test
    fun `회원이 본인 소유 스토리로 채팅을 생성하면 201이다`() {
        // 소유자 있는 스토리 채팅 생성은 교차 접근 차단의 영향을 받지 않는다(회귀 가드).
        val member = saveUser("작가")
        val story = storyRepository.save(Story(title = "내 스토리", userId = member.id))

        restTestClient.post()
            .uri("/api/v1/chats")
            .header("Authorization", "Bearer ${jwtTokenProvider.issueAccessToken(member.publicId)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}"}""")
            .exchange()
            .expectStatus().isCreated
    }

    @Test
    fun `회원이 공개 발행된 타인 스토리로 채팅을 생성하면 201이다`() {
        // 소유자가 있는 공개 스토리는 다른 회원도 채팅을 시작할 수 있다(공개 플레이 유지).
        val author = saveUser("작가")
        val reader = saveUser("독자")
        val story = storyRepository.save(Story(title = "공개작", userId = author.id)) // 기본 PUBLISHED·PUBLIC

        restTestClient.post()
            .uri("/api/v1/chats")
            .header("Authorization", "Bearer ${jwtTokenProvider.issueAccessToken(reader.publicId)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}"}""")
            .exchange()
            .expectStatus().isCreated
    }

    // ---- 읽기 게이트(KNK-401, KNK-1145): 타인 스토리의 공개 여부 ----

    @Test
    fun `회원이 타인의 비공개(PRIVATE) 스토리로 채팅을 생성하면 404다`() {
        // 존재를 드러내지 않는다 — 403(권한 없음)이면 "그 UUID의 스토리는 있다"가 새어나간다.
        val author = saveUser("작가")
        val reader = saveUser("독자")
        val story = storyRepository.save(
            Story(title = "비공개작", userId = author.id, visibility = StoryVisibility.PRIVATE),
        )

        restTestClient.post()
            .uri("/api/v1/chats")
            .header("Authorization", "Bearer ${jwtTokenProvider.issueAccessToken(reader.publicId)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}"}""")
            .exchange()
            .expectStatus().isNotFound
            .expectBody()
            .jsonPath("$.status").isEqualTo(404)
            .jsonPath("$.message").isEqualTo("스토리를 찾을 수 없습니다.")

        assertThat(storyChatRepository.count()).isZero()
    }

    @Test
    fun `회원이 타인의 초안(DRAFT) 스토리로 채팅을 생성하면 404다`() {
        // 공개 범위가 PUBLIC이어도 발행 전이면 읽을 수 없다(PUBLISHED ∧ PUBLIC 둘 다 필요).
        val author = saveUser("작가")
        val reader = saveUser("독자")
        val story = storyRepository.save(
            Story(title = "초안", userId = author.id, status = StoryStatus.DRAFT),
        )

        restTestClient.post()
            .uri("/api/v1/chats")
            .header("Authorization", "Bearer ${jwtTokenProvider.issueAccessToken(reader.publicId)}")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}"}""")
            .exchange()
            .expectStatus().isNotFound
            .expectBody()
            .jsonPath("$.status").isEqualTo(404)
            .jsonPath("$.message").isEqualTo("스토리를 찾을 수 없습니다.")

        assertThat(storyChatRepository.count()).isZero()
    }

    @Test
    fun `비로그인 사용자가 타인 회원의 공개 스토리로 채팅을 생성하면 201이다`() {
        // 게스트도 회원 소유 공개 스토리로 소유자 없는 채팅을 시작할 수 있다.
        val author = saveUser("작가")
        val story = storyRepository.save(Story(title = "공개작", userId = author.id)) // 기본 PUBLISHED·PUBLIC

        restTestClient.post()
            .uri("/api/v1/chats")
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"storyId":"${story.publicId}"}""")
            .exchange()
            .expectStatus().isCreated

        val chat = storyChatRepository.findAll().single()
        assertThat(chat.userId).isNull()
        assertThat(chat.storyId).isEqualTo(story.id)
    }

    private fun saveUser(nickname: String): User =
        userRepository.save(User(nickname = nickname, status = UserStatus.ACTIVE))
}
