package com.knk.manyak.chat.controller

import com.knk.manyak.chat.client.ChatCharacterImageEvent
import com.knk.manyak.chat.dto.MessageRole
import com.knk.manyak.chat.entity.StoryChat
import com.knk.manyak.chat.entity.StoryMessage
import com.knk.manyak.chat.repository.StoryChatRepository
import com.knk.manyak.chat.repository.StoryMessageRepository
import com.knk.manyak.story.entity.Story
import com.knk.manyak.image.service.ImageModerationStatus
import com.knk.manyak.story.entity.StoryCharacter
import com.knk.manyak.story.entity.StoryCharacterImage
import com.knk.manyak.story.repository.StoryCharacterImageRepository
import com.knk.manyak.story.repository.StoryCharacterRepository
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.story.service.StoryPublicSnapshotService
import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.story.dto.StoryStatus
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.ScriptedAiIntegrationTest
import com.knk.manyak.support.awaitGenerationReleased
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient

/**
 * KNK-943: 채팅 인물 이미지 전달.
 *
 * - 채팅 턴 AI 요청에 `story_characters`의 인물-URL 매핑을 싣는다(이미지 없는 인물은 제외).
 * - AI가 스트리밍 중 보내는 `character_image` 이벤트를 프론트에 그대로 중계한다.
 *
 * AI 클라이언트는 공용 페이크([GatedChatTurnAiClientConfig])를 @Import해 쓴다 — 중첩 @TestConfiguration은
 * 클래스마다 Spring 컨텍스트를 하나씩 늘려 캐시 상한 축출로 이어진다(KNK-686, SpringContextBudgetGuardTests).
 */
class ChatCharacterImageIntegrationTests : ScriptedAiIntegrationTest() {

    @Autowired private lateinit var generationStore: com.knk.manyak.chat.service.ChatGenerationStore

    @Autowired private lateinit var aiLogs: com.knk.manyak.global.observability.aicall.AiCallLogRepository
    @Autowired private lateinit var imageRecorder: com.knk.manyak.global.observability.aicall.ChatImageAiCallRecorder
    @Autowired private lateinit var trials: com.knk.manyak.credit.service.GuestTrialLimitService
    @Autowired private lateinit var restTestClient: RestTestClient
    @Autowired private lateinit var storyRepository: StoryRepository
    @Autowired private lateinit var storyCharacterRepository: StoryCharacterRepository
    @Autowired private lateinit var storyCharacterImageRepository: StoryCharacterImageRepository
    @Autowired private lateinit var storyChatRepository: StoryChatRepository
    @Autowired private lateinit var storyMessageRepository: StoryMessageRepository
    @Autowired private lateinit var snapshotService: StoryPublicSnapshotService
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var databaseCleaner: DatabaseCleaner

    @BeforeEach
    fun setUp() {
        GatedChatTurnAiClientConfig.reset()
        databaseCleaner.cleanAll()
    }

    @AfterEach
    fun tearDown() {
        GatedChatTurnAiClientConfig.reset()
    }

    @Test
    fun `채팅 요청에 이미지가 있는 인물만 매핑으로 싣는다`() {
        val story = seedStory()
        // 이미지 생성에 실패한 인물(image_url NULL)은 매핑에서 제외한다 — AI가 URL 없는 태그를 만들 수 없어야 한다.
        seedCharacter(story, "강진우", "https://cdn.test/characters/generated/s/a.webp")
        seedCharacter(story, "이서연", null)
        seedCharacter(story, "박도윤", "https://cdn.test/characters/generated/s/c.webp")
        val chat = storyChatRepository.save(StoryChat(storyId = story.id))

        stream(chat, "문을 연다.")

        val mappings = GatedChatTurnAiClientConfig.lastRequest!!.characterImages
        assertThat(mappings.map { it.name }).containsExactly("강진우", "박도윤")
        assertThat(mappings.map { it.imageUrl }).containsExactly(
            "https://cdn.test/characters/generated/s/a.webp",
            "https://cdn.test/characters/generated/s/c.webp",
        )
    }

    @Test
    fun `인물 이미지가 여러 장이면 전부 이름과 함께 싣는다`() {
        // KNK-1126: 정본이 story_character_images로 옮겨가 인물당 여러 장을 싣는다. 같은 name의 항목이
        // 여러 개이고 image_name이 그것을 가른다(고르는 판정은 AI 몫 — KNK-1199).
        val story = seedStory()
        val character = seedCharacter(story, "강진우", "https://cdn.test/characters/generated/s/a.webp")
        storyCharacterImageRepository.save(
            StoryCharacterImage(
                character = character,
                imageName = "강진우_웃음",
                imageUrl = "https://cdn.test/characters/uploaded/s/smile.webp",
                sortOrder = 1,
            ),
        )
        val chat = storyChatRepository.save(StoryChat(storyId = story.id))

        stream(chat, "문을 연다.")

        val mappings = GatedChatTurnAiClientConfig.lastRequest!!.characterImages
        assertThat(mappings.map { it.name }).containsExactly("강진우", "강진우")
        assertThat(mappings.map { it.imageName }).containsExactly("강진우_기본", "강진우_웃음")
    }

    @Test
    fun `검수를 통과하지 못한 인물 이미지는 AI에게 보내지 않는다`() {
        val story = seedStory()
        val character = seedCharacter(story, "강진우", "https://cdn.test/characters/generated/s/a.webp")
        storyCharacterImageRepository.save(
            StoryCharacterImage(
                character = character,
                imageName = "강진우_대기",
                imageUrl = "https://cdn.test/characters/uploaded/s/pending.webp",
                sortOrder = 1,
                moderationStatus = ImageModerationStatus.PENDING,
            ),
        )
        val chat = storyChatRepository.save(StoryChat(storyId = story.id))

        stream(chat, "문을 연다.")

        assertThat(GatedChatTurnAiClientConfig.lastRequest!!.characterImages.map { it.imageName })
            .containsExactly("강진우_기본")
    }

    @Test
    fun `인물이 없거나 이미지가 전부 없으면 빈 배열을 싣는다`() {
        val story = seedStory()
        seedCharacter(story, "이서연", null)
        val chat = storyChatRepository.save(StoryChat(storyId = story.id))

        stream(chat, "문을 연다.")

        assertThat(GatedChatTurnAiClientConfig.lastRequest!!.characterImages).isEmpty()
    }

    @Test
    fun `재생성 요청에도 같은 매핑을 싣는다`() {
        val story = seedStory()
        seedCharacter(story, "강진우", "https://cdn.test/characters/generated/s/a.webp")
        val chat = storyChatRepository.save(StoryChat(storyId = story.id, currentTurn = 1))
        storyMessageRepository.save(
            StoryMessage(chatId = chat.id, role = MessageRole.USER, content = "문을 연다.", messageOrder = 1),
        )
        val assistant = storyMessageRepository.save(
            StoryMessage(chatId = chat.id, role = MessageRole.ASSISTANT, content = "문이 열렸다.", messageOrder = 2),
        )

        restTestClient.post()
            .uri("/api/v1/chats/${chat.publicId}/turns/regenerate/stream")
            .header("X-Manyak-Device-Id", "test-device")
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM)
            .body("""{"turnId":${assistant.id}}""")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .returnResult()

        assertThat(GatedChatTurnAiClientConfig.lastRequest!!.characterImages.map { it.name }).containsExactly("강진우")
    }

    @Test
    fun `AI의 character_image 이벤트를 프론트에 그대로 중계한다`() {
        val story = seedStory()
        seedCharacter(story, "강진우", "https://cdn.test/characters/generated/s/a.webp")
        val chat = storyChatRepository.save(StoryChat(storyId = story.id))
        GatedChatTurnAiClientConfig.nextCharacterImage = ChatCharacterImageEvent(
            name = "강진우",
            imageUrl = "https://cdn.test/characters/generated/s/a.webp",
        )

        val body = stream(chat, "문을 연다.")

        assertThat(body).contains("event:character_image")
        assertThat(body).contains("\"name\":\"강진우\"")
        // 프론트 계약 키는 imageUrl(camelCase)이다 — 이 스트림의 다른 이벤트와 표기를 맞췄고 AI 실물과도 같다.
        assertThat(body).contains("\"imageUrl\":\"https://cdn.test/characters/generated/s/a.webp\"")
        assertThat(body).doesNotContain("image_url")
        // 본문 토큰·완료 계약은 그대로다(인물 이미지는 본문에 마커를 남기지 않는다).
        assertThat(body).contains("event:token")
        assertThat(body).contains("event:completed")
        assertThat(body).contains("\"aiOutput\"")
    }

    @Test
    fun `AI가 character_image를 보내지 않으면 이벤트도 나가지 않는다`() {
        val story = seedStory()
        val chat = storyChatRepository.save(StoryChat(storyId = story.id))

        val body = stream(chat, "문을 연다.")

        assertThat(body).doesNotContain("character_image")
        assertThat(body).contains("event:completed")
    }

    @Test
    fun `실시간 이미지 검증 탈락은 저장 마커를 제거하고 이미지 체험만 복원한다`() {
        GatedChatTurnAiClientConfig.realtimeEnabled = true
        val chat = storyChatRepository.save(StoryChat(storyId = seedStory().id))
        val body = stream(chat, "살펴본다")
        assertThat(GatedChatTurnAiClientConfig.lastRequest!!.imageSlots).hasSize(1)
        assertThat(body).contains("event:completed").doesNotContain("[[https://cdn.test/chat-images/")
        val saved = storyMessageRepository.findAll().filter { it.chatId == chat.id && it.role == MessageRole.ASSISTANT }.single()
        assertThat(saved.content).isEqualTo("\n본문")
        assertThat(trials.usage(null, "test-device", com.knk.manyak.credit.service.GuestTrialLimitService.Counter.CHAT_IMAGE).used).isZero()
        assertThat(trials.usage(null, "test-device", com.knk.manyak.credit.service.GuestTrialLimitService.Counter.CHAT_TURN).used).isEqualTo(1)
    }

    @Test
    fun `실시간 이미지 성공은 마커를 저장하고 재생성은 새 슬롯을 쓴다`() {
        GatedChatTurnAiClientConfig.realtimeEnabled = true
        GatedChatTurnAiClientConfig.realtimeExists = true
        val chat = storyChatRepository.save(StoryChat(storyId = seedStory().id))
        assertThat(stream(chat, "살펴본다")).contains("[[https://cdn.test/chat-images/")
        val first = GatedChatTurnAiClientConfig.lastRequest!!.imageSlots.single()
        val turn = storyMessageRepository.findAll().single { it.chatId == chat.id && it.role == MessageRole.ASSISTANT }
        restTestClient.post().uri("/api/v1/chats/${chat.publicId}/turns/regenerate/stream")
            .header("X-Manyak-Device-Id", "test-device").contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM).body("""{"turnId":${turn.id}}""")
            .exchange().expectStatus().isOk.expectBody(String::class.java).returnResult()
        val second = GatedChatTurnAiClientConfig.lastRequest!!.imageSlots.single()
        assertThat(second.key).isNotEqualTo(first.key).startsWith("chat-images/${chat.publicId}/1-")
        val imageLogs = aiLogs.findAll().filter { it.feature.value == "chat_image" }
        assertThat(imageLogs).hasSize(2).allMatch { it.status.name == "SUCCEEDED" && it.turnNumber == 1 && it.chatId == chat.publicId }

        assertThat(trials.usage(null, "test-device", com.knk.manyak.credit.service.GuestTrialLimitService.Counter.CHAT_IMAGE).used).isEqualTo(2)
    }

    @Test
    fun `비공개로 되돌린 뒤 바꾼 인물 이미지는 타인의 채팅 AI 요청에 실리지 않는다`() {
        // 설정·사건·엔딩과 같은 규칙이다(KNK-1065): 읽기 권한이 없는 독자에게는 마지막 공개 버전만 간다.
        // 인물 이미지만 라이브 행을 읽으면 비공개 개작이 생성 결과로 새어 나간다(PR #273 Codex P1).
        val owner = userRepository.save(User(nickname = "제작자", status = UserStatus.ACTIVE))
        val story = storyRepository.save(
            Story(
                userId = owner.id,
                title = "공개 스토리",
                genre = "판타지",
                status = StoryStatus.PUBLISHED,
                visibility = StoryVisibility.PUBLIC,
            ),
        )
        seedCharacter(story, "강진우", "https://cdn.test/characters/generated/s/public.webp")
        snapshotService.refresh(story)

        // 비공개로 되돌린 뒤 인물을 개명하고 이미지를 갈아끼운다(수정 API가 하는 일과 같은 결과).
        story.visibility = StoryVisibility.PRIVATE
        storyRepository.save(story)
        val character = storyCharacterRepository.findByStoryIdOrderByIdAsc(story.id).single()
        character.name = "비밀인물"
        storyCharacterRepository.save(character)
        storyCharacterImageRepository.deleteAll(
            storyCharacterImageRepository.findByCharacterIdOrderBySortOrderAscIdAsc(character.id),
        )
        storyCharacterImageRepository.save(
            StoryCharacterImage(
                character = character,
                imageName = "비밀인물_기본",
                imageUrl = "https://cdn.test/characters/uploaded/s/secret.webp",
            ),
        )

        // 타인(게스트)의 진행 중 채팅이 다음 턴을 돌린다.
        stream(storyChatRepository.save(StoryChat(storyId = story.id)), "문을 연다.")

        val mappings = GatedChatTurnAiClientConfig.lastRequest!!.characterImages
        assertThat(mappings.map { it.name }).containsExactly("강진우")
        assertThat(mappings.map { it.imageUrl })
            .containsExactly("https://cdn.test/characters/generated/s/public.webp")
    }

    @Test
    fun `공개 스토리면 인물 이미지는 현재 값을 따라간다`() {
        // 공개 상태의 밸런스 패치는 진행 중 채팅에도 반영돼야 한다(스냅샷은 비공개 전환 이후만 멈춘다).
        val owner = userRepository.save(User(nickname = "제작자", status = UserStatus.ACTIVE))
        val story = storyRepository.save(
            Story(
                userId = owner.id,
                title = "공개 스토리",
                genre = "판타지",
                status = StoryStatus.PUBLISHED,
                visibility = StoryVisibility.PUBLIC,
            ),
        )
        seedCharacter(story, "강진우", "https://cdn.test/characters/generated/s/old.webp")
        snapshotService.refresh(story)
        val character = storyCharacterRepository.findByStoryIdOrderByIdAsc(story.id).single()
        storyCharacterImageRepository.deleteAll(storyCharacterImageRepository.findAll())
        storyCharacterImageRepository.save(
            StoryCharacterImage(
                character = character,
                imageName = "강진우_기본",
                imageUrl = "https://cdn.test/characters/uploaded/s/new.webp",
            ),
        )

        stream(storyChatRepository.save(StoryChat(storyId = story.id)), "문을 연다.")

        assertThat(GatedChatTurnAiClientConfig.lastRequest!!.characterImages.map { it.imageUrl })
            .containsExactly("https://cdn.test/characters/uploaded/s/new.webp")
    }

    @Test
    fun `업로드 이미지뿐인 스토리는 실시간 이미지 위치를 발급하지 않고 저장 이미지는 그대로 싣는다`() {
        // 사용자가 올린 사진이 실시간 이미지 편집 원본이 되지 않게 한다. 위치가 없으면 AI는 저장 이미지 선택만 한다.
        GatedChatTurnAiClientConfig.realtimeEnabled = true
        GatedChatTurnAiClientConfig.realtimeExists = true
        val story = seedStory()
        seedCharacter(story, "강진우", "https://cdn.test/characters/uploaded/s/a.webp")
        seedCharacter(story, "이서연", "https://cdn.test/characters/uploaded/moderated/b.webp")
        val chat = storyChatRepository.save(StoryChat(storyId = story.id))

        stream(chat, "문을 연다.")

        val request = GatedChatTurnAiClientConfig.lastRequest!!
        assertThat(request.imageSlots).isEmpty()
        assertThat(request.characterImages.map { it.imageUrl }).containsExactly(
            "https://cdn.test/characters/uploaded/s/a.webp",
            "https://cdn.test/characters/uploaded/moderated/b.webp",
        )
        // 위치를 발급하지 않았으니 이미지 체험을 쓰지 않고 이미지 호출 기록도 남기지 않는다.
        assertThat(trials.usage(null, "test-device", com.knk.manyak.credit.service.GuestTrialLimitService.Counter.CHAT_IMAGE).used).isZero()
        assertThat(aiLogs.findAll().filter { it.feature.value == "chat_image" }).isEmpty()
    }

    @Test
    fun `운영 오리지널은 업로드 이미지뿐이어도 위치를 발급하고 업로드를 부모 후보로 유지한다`() {
        // 오리지널은 공식 계정 소유 스토리다(관리자 오리지널, KNK-2498 안 3). 운영자가 올린 이미지라 편집 원본으로 계속 쓴다.
        GatedChatTurnAiClientConfig.realtimeEnabled = true
        GatedChatTurnAiClientConfig.realtimeExists = true
        val official = userRepository.save(
            User(publicId = java.util.UUID.fromString(com.knk.manyak.support.IntegrationTest.OFFICIAL_USER_PUBLIC_ID), nickname = "공식", status = UserStatus.ACTIVE),
        )
        val story = storyRepository.save(
            Story(userId = official.id, title = "오리지널", genre = "판타지", status = StoryStatus.PUBLISHED, visibility = StoryVisibility.PUBLIC),
        )
        seedCharacter(story, "강진우", "https://cdn.test/characters/uploaded/moderated/a.webp")
        val chat = storyChatRepository.save(StoryChat(storyId = story.id))

        stream(chat, "문을 연다.")

        val request = GatedChatTurnAiClientConfig.lastRequest!!
        assertThat(request.imageSlots).hasSize(1)
        assertThat(request.characterImages.map { it.imageUrl })
            .containsExactly("https://cdn.test/characters/uploaded/moderated/a.webp")
    }

    @Test
    fun `공식 계정이 아닌 회원의 공개 스토리는 업로드 이미지를 부모 후보에서 뺀다`() {
        GatedChatTurnAiClientConfig.realtimeEnabled = true
        GatedChatTurnAiClientConfig.realtimeExists = true
        userRepository.save(
            User(publicId = java.util.UUID.fromString(com.knk.manyak.support.IntegrationTest.OFFICIAL_USER_PUBLIC_ID), nickname = "공식", status = UserStatus.ACTIVE),
        )
        val owner = userRepository.save(User(nickname = "제작자", status = UserStatus.ACTIVE))
        val story = storyRepository.save(
            Story(userId = owner.id, title = "회원 스토리", genre = "판타지", status = StoryStatus.PUBLISHED, visibility = StoryVisibility.PUBLIC),
        )
        seedCharacter(story, "강진우", "https://cdn.test/characters/uploaded/moderated/a.webp")
        val chat = storyChatRepository.save(StoryChat(storyId = story.id))

        stream(chat, "문을 연다.")

        val request = GatedChatTurnAiClientConfig.lastRequest!!
        assertThat(request.imageSlots).isEmpty()
        assertThat(request.characterImages.map { it.imageUrl })
            .containsExactly("https://cdn.test/characters/uploaded/moderated/a.webp")
    }

    @Test
    fun `생성 이미지와 업로드가 섞인 스토리는 위치를 발급하고 부모 후보에서 업로드를 뺀다`() {
        GatedChatTurnAiClientConfig.realtimeEnabled = true
        GatedChatTurnAiClientConfig.realtimeExists = true
        val story = seedStory()
        val character = seedCharacter(story, "강진우", "https://cdn.test/characters/generated/s/a.webp")
        storyCharacterImageRepository.save(
            StoryCharacterImage(
                character = character,
                imageName = "강진우_웃음",
                imageUrl = "https://cdn.test/characters/uploaded/s/smile.webp",
                sortOrder = 1,
            ),
        )
        seedCharacter(story, "이서연", "https://cdn.test/characters/uploaded/s/b.webp")
        val chat = storyChatRepository.save(StoryChat(storyId = story.id))

        stream(chat, "문을 연다.")

        val request = GatedChatTurnAiClientConfig.lastRequest!!
        assertThat(request.imageSlots).hasSize(1)
        assertThat(request.characterImages.map { it.imageName }).containsExactly("강진우_기본")
        assertThat(request.characterImages.map { it.imageUrl })
            .containsExactly("https://cdn.test/characters/generated/s/a.webp")
    }

    @Test
    fun `생성 이미지뿐인 스토리는 위치를 발급하고 인물 이미지를 전부 싣는다`() {
        GatedChatTurnAiClientConfig.realtimeEnabled = true
        GatedChatTurnAiClientConfig.realtimeExists = true
        val story = seedStory()
        seedCharacter(story, "강진우", "https://cdn.test/characters/generated/s/a.webp")
        seedCharacter(story, "박도윤", "https://cdn.test/characters/originals/s/c.webp")
        val chat = storyChatRepository.save(StoryChat(storyId = story.id))

        stream(chat, "문을 연다.")

        val request = GatedChatTurnAiClientConfig.lastRequest!!
        assertThat(request.imageSlots).hasSize(1)
        assertThat(request.characterImages.map { it.imageUrl }).containsExactly(
            "https://cdn.test/characters/generated/s/a.webp",
            "https://cdn.test/characters/originals/s/c.webp",
        )
    }

    @Test fun `이미지 관측 적재 오류에도 HTTP 스트림은 completed로 끝난다`() {
        GatedChatTurnAiClientConfig.realtimeEnabled = true
        GatedChatTurnAiClientConfig.realtimeExists = true
        val old = org.springframework.test.util.ReflectionTestUtils.getField(imageRecorder, "repository")
        val broken = org.mockito.Mockito.mock(com.knk.manyak.global.observability.aicall.AiCallLogRepository::class.java)
        org.mockito.Mockito.`when`(broken.saveAndFlush(org.mockito.Mockito.any(com.knk.manyak.global.observability.aicall.AiCallLog::class.java))).thenThrow(IllegalStateException("db unavailable"))
        org.springframework.test.util.ReflectionTestUtils.setField(imageRecorder, "repository", broken)
        try {
            val chat = storyChatRepository.save(StoryChat(storyId = seedStory().id))
            assertThat(stream(chat, "살펴본다")).contains("event:completed").doesNotContain("event:error")
            assertThat(storyMessageRepository.findByChatIdOrderByMessageOrderAsc(chat.id)).hasSize(2)
        } finally { org.springframework.test.util.ReflectionTestUtils.setField(imageRecorder, "repository", old) }
    }

    private fun seedStory(): Story = storyRepository.save(Story(title = "인물 이미지 스토리", genre = "판타지"))

    /**
     * 인물과 그 인물의 이미지 한 장을 심는다. 정본이 `story_character_images`로 옮겨가(KNK-1126, V76)
     * 컴파일이 만든 첫 장의 이름 규칙(`{이름}_기본`)을 그대로 쓴다. [imageUrl]이 null이면 이미지 없는 인물이다.
     */
    private fun seedCharacter(story: Story, name: String, imageUrl: String?): StoryCharacter {
        val character = storyCharacterRepository.save(StoryCharacter(story = story, name = name, imageUrl = imageUrl))
        imageUrl?.let {
            storyCharacterImageRepository.save(
                StoryCharacterImage(
                    character = character,
                    imageName = StoryCharacterImage.defaultImageNameOf(name),
                    imageUrl = it,
                ),
            )
        }
        return character
    }

    private fun stream(chat: StoryChat, userInput: String): String {
        val body = restTestClient.post()
            .uri("/api/v1/chats/${chat.publicId}/turns/stream")
            .header("X-Manyak-Device-Id", "test-device")
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM)
            .body("""{"userInput":"$userInput"}""")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .returnResult()
            .responseBody
            ?: error("스트리밍 응답 본문이 비어 있습니다.")
        generationStore.awaitGenerationReleased(chat.publicId.toString())
        return body
    }
}
