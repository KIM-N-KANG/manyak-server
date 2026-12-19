package com.knk.manyak.chat.controller

import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.chat.client.ChatCharacterImageEvent
import com.knk.manyak.chat.client.ChatChoicesResult
import com.knk.manyak.chat.client.ChatTurnAiClient
import com.knk.manyak.chat.client.ChatTurnAiRequest
import com.knk.manyak.chat.client.ChatTurnAiResult
import com.knk.manyak.chat.client.ChatTurnKind
import com.knk.manyak.chat.dto.MessageRole
import com.knk.manyak.chat.entity.StoryChat
import com.knk.manyak.chat.repository.StoryChatRepository
import com.knk.manyak.chat.repository.StoryMessageRepository
import com.knk.manyak.chat.service.ChatGenerationStore
import com.knk.manyak.chat.service.ChatModelService
import com.knk.manyak.chat.service.ChatService
import com.knk.manyak.credit.dto.CreditReason
import com.knk.manyak.credit.repository.CreditTransactionRepository
import com.knk.manyak.credit.service.CreditPolicyService
import com.knk.manyak.credit.service.CreditWalletService
import com.knk.manyak.credit.service.GuestTrialLimitService
import com.knk.manyak.credit.service.GuestTrialLimitService.Counter
import com.knk.manyak.global.observability.AiTraceLink
import com.knk.manyak.global.observability.aicall.AiCallLogRepository
import com.knk.manyak.image.service.UploadedImageStorage
import com.knk.manyak.image.service.UploadedObject
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.ScriptedAi
import com.knk.manyak.support.ScriptedAiIntegrationTest
import com.knk.manyak.support.awaitGenerationReleased
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * 위기 안내 턴(KNK-2501, AI 계약 KNK-2496) 통합 검증.
 *
 * completed의 turnKind가 CRISIS_NOTICE면 서버는 턴을 저장하되 턴 비용을 저장 커밋 뒤에 되돌리고(회원 이프, 회원 LITE 체험,
 * 게스트 체험), 선택지 생성 요청에는 AI 없이 200 빈 목록을 돌려준다. 앱(iOS, 웹, 안드로이드)은 빈 목록을 "선택지 없음"으로
 * 그리므로 앱 수정 없이 동작한다.
 */
class ChatCrisisNoticeTurnIntegrationTests : ScriptedAiIntegrationTest() {
    @Autowired private lateinit var restTestClient: RestTestClient
    @Autowired private lateinit var storyRepository: StoryRepository
    @Autowired private lateinit var storyChatRepository: StoryChatRepository
    @Autowired private lateinit var storyMessageRepository: StoryMessageRepository
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var jwtTokenProvider: JwtTokenProvider
    @Autowired private lateinit var creditWalletService: CreditWalletService
    @Autowired private lateinit var transactionRepository: CreditTransactionRepository
    @Autowired private lateinit var creditPolicyService: CreditPolicyService
    @Autowired private lateinit var chatModelService: ChatModelService
    @Autowired private lateinit var trials: GuestTrialLimitService
    @Autowired private lateinit var generationStore: ChatGenerationStore
    @Autowired private lateinit var aiLogs: AiCallLogRepository
    @Autowired private lateinit var meterRegistry: MeterRegistry
    @Autowired private lateinit var databaseCleaner: DatabaseCleaner

    private val chatTurnCost: Long get() = chatModelService.litePrice()

    @BeforeEach
    fun setUp() {
        databaseCleaner.cleanAll()
        creditPolicyService.refresh()
        turnKind = ChatTurnKind.CRISIS_NOTICE
        nextChoices = listOf("주변을 살핀다.", "한 걸음 나선다.", "자리를 벗어난다.")
        choicesCalls.set(0)
        beforeReturn = {}
        realtimeEnabled = false
        ScriptedAi.chat = fakeAi
        ScriptedAi.imageStorage = fakeImageStorage
    }

    @Test
    fun `위기 안내 턴은 회원 이프를 저장 뒤 환불하고 선택지는 AI 없이 200 빈 목록이다`() {
        val member = drainedMember("위기회원")
        val seed = chatTurnCost * 3
        creditWalletService.reward(member.id, seed, CreditReason.SIGNUP_REWARD, "signup:${member.id}")
        val chat = storyChatRepository.save(StoryChat(storyId = seedStory().id, userId = member.id))
        val beforeCrisisRefund = refundCount(ChatService.OUTCOME_CRISIS_NOTICE)
        val beforeFailureRefund = refundCount(ChatService.OUTCOME_SUCCESS)

        val body = streamAsMember(chat, member)

        assertThat(body).contains("event:completed").contains("\"choices\":[]")
        val assistant = lastAssistant(chat)
        assertThat(assistant.turnKind).isEqualTo(ChatTurnKind.CRISIS_NOTICE)
        await().atMost(Duration.ofSeconds(5)).untilAsserted {
            assertThat(creditWalletService.balanceOf(member.id)).isEqualTo(seed)
        }
        val ledger = transactionRepository.findAll()
        val charge = ledger.single { it.reason == CreditReason.CHAT_TURN }
        val refund = ledger.single { it.reason == CreditReason.REFUND }
        assertThat(refund.amount).isEqualTo(chatTurnCost)
        assertThat(refund.idempotencyKey).isEqualTo("refund:charge:${charge.id}")
        // 저장된 턴은 차감 행을 그대로 가리킨다. 대사 배치는 연결된 차감을 환불 대상으로 보지 않고, 같은 멱등 키라 이중 환불도 없다.
        assertThat(assistant.creditTransactionId).isEqualTo(charge.id)
        assertThat(refundCount(ChatService.OUTCOME_CRISIS_NOTICE)).isEqualTo(beforeCrisisRefund + 1)
        assertThat(refundCount(ChatService.OUTCOME_SUCCESS)).isEqualTo(beforeFailureRefund)

        repeat(2) {
            val choices = requestChoices(chat, assistant.id, member)
            assertThat(choices).isEqualTo("""{"choices":[]}""")
        }
        assertThat(choicesCalls.get()).isZero()
        assertThat(aiLogs.findAll().none { it.feature.value == "choice_generation" }).isTrue()
    }

    @Test
    fun `위기 안내 턴은 회원 LITE 체험을 되돌린다`() {
        val member = userRepository.save(User(nickname = "체험회원", status = UserStatus.ACTIVE))
        val chat = storyChatRepository.save(StoryChat(storyId = seedStory().id, userId = member.id))

        streamAsMember(chat, member)

        await().atMost(Duration.ofSeconds(5)).untilAsserted {
            assertThat(trials.usage(member.id, null, Counter.CHAT_TURN).used).isZero()
        }
        assertThat(transactionRepository.findAll().none { it.reason == CreditReason.CHAT_TURN }).isTrue()
        assertThat(lastAssistant(chat).turnKind).isEqualTo(ChatTurnKind.CRISIS_NOTICE)
    }

    @Test
    fun `위기 안내 턴은 게스트 체험을 되돌린다`() {
        val chat = storyChatRepository.save(StoryChat(storyId = seedStory().id))

        streamAsGuest(chat)

        await().atMost(Duration.ofSeconds(5)).untilAsserted {
            assertThat(trials.usage(null, DEVICE, Counter.CHAT_TURN).used).isZero()
        }
        assertThat(lastAssistant(chat).turnKind).isEqualTo(ChatTurnKind.CRISIS_NOTICE)
    }

    @Test
    fun `이야기 턴은 지금처럼 과금하고 턴 종류를 비워 둔다`() {
        turnKind = ChatTurnKind.STORY
        val chat = storyChatRepository.save(StoryChat(storyId = seedStory().id))

        streamAsGuest(chat)

        assertThat(trials.usage(null, DEVICE, Counter.CHAT_TURN).used).isEqualTo(1)
        assertThat(lastAssistant(chat).turnKind).isNull()
    }

    @Test
    fun `재생성으로 위기 안내 턴이 이야기 턴이 되면 선택지를 다시 만든다`() {
        val chat = storyChatRepository.save(StoryChat(storyId = seedStory().id))
        streamAsGuest(chat)
        val turnId = lastAssistant(chat).id
        assertThat(requestChoices(chat, turnId, null)).isEqualTo("""{"choices":[]}""")

        turnKind = ChatTurnKind.STORY
        regenerateAsGuest(chat, turnId)

        assertThat(lastAssistant(chat).turnKind).isNull()
        assertThat(requestChoices(chat, turnId, null)).contains("주변을 살핀다.")
        assertThat(choicesCalls.get()).isEqualTo(1)

        // 반대로 재생성이 위기 안내 턴을 내면 다시 표시하고 기존 선택지가 있어도 빈 목록을 돌려준다.
        turnKind = ChatTurnKind.CRISIS_NOTICE
        regenerateAsGuest(chat, turnId)
        assertThat(lastAssistant(chat).turnKind).isEqualTo(ChatTurnKind.CRISIS_NOTICE)
        assertThat(requestChoices(chat, turnId, null)).isEqualTo("""{"choices":[]}""")
        assertThat(choicesCalls.get()).isEqualTo(1)
    }

    @Test
    fun `위기 안내 턴의 저장이 롤백되면 실패 환불로 한 번만 되돌린다`() {
        // 환불을 저장 트랜잭션 안으로 옮기면 refundGate가 먼저 닫혀, 저장 롤백 뒤 finally의 실패 환불이 건너뛰어지고
        // 원장 환불도 함께 롤백돼 이프를 잃는다. 커밋 뒤 환불 위치를 이 시나리오로 고정한다.
        val member = drainedMember("롤백회원")
        val seed = chatTurnCost * 3
        creditWalletService.reward(member.id, seed, CreditReason.SIGNUP_REWARD, "signup:${member.id}")
        val chat = storyChatRepository.save(StoryChat(storyId = seedStory().id, userId = member.id))
        // AI 응답 중에 채팅이 바뀌어 저장이 CHAT_TURN_STALE로 롤백된다.
        beforeReturn = {
            storyChatRepository.save(storyChatRepository.findById(chat.id).orElseThrow().apply { revision += 1 })
        }
        val beforeCrisisRefund = refundCount(ChatService.OUTCOME_CRISIS_NOTICE)

        val body = streamAsMember(chat, member)

        assertThat(body).contains("event:error").doesNotContain("event:completed")
        await().atMost(Duration.ofSeconds(5)).untilAsserted {
            assertThat(creditWalletService.balanceOf(member.id)).isEqualTo(seed)
        }
        assertThat(transactionRepository.findAll().count { it.reason == CreditReason.REFUND }).isEqualTo(1)
        assertThat(refundCount(ChatService.OUTCOME_CRISIS_NOTICE)).isEqualTo(beforeCrisisRefund)
        assertThat(storyMessageRepository.findByChatIdOrderByMessageOrderAsc(chat.id)).isEmpty()
    }

    @Test
    fun `위기 안내 턴이 실시간 이미지를 건너뛰면 이미지 실패와 다른 코드로 남기고 이미지 체험을 되돌린다`() {
        realtimeEnabled = true
        val chat = storyChatRepository.save(StoryChat(storyId = seedStory().id))

        streamAsGuest(chat)

        val imageLog = aiLogs.findAll().single { it.feature.value == "chat_image" }
        assertThat(imageLog.errorCode).isEqualTo(ChatService.IMAGE_SKIPPED_CRISIS_NOTICE)
        assertThat(trials.usage(null, DEVICE, Counter.CHAT_IMAGE).used).isZero()
        assertThat(trials.usage(null, DEVICE, Counter.CHAT_TURN).used).isZero()
    }

    private fun seedStory(): Story = storyRepository.save(Story(title = "위기 안내 스토리", genre = "판타지"))

    private fun lastAssistant(chat: StoryChat) =
        storyMessageRepository.findByChatIdOrderByMessageOrderAsc(chat.id).last { it.role == MessageRole.ASSISTANT }

    // 회원 LITE 체험을 먼저 소진해 이프 차감 경로를 본다(스펙 §4-3-7 B13).
    private fun drainedMember(nickname: String): User =
        userRepository.save(User(nickname = nickname, status = UserStatus.ACTIVE)).also { member ->
            while (trials.reserveMember(member.id, Counter.CHAT_TURN)) { /* drain */ }
        }

    private fun streamAsMember(chat: StoryChat, member: User): String =
        stream("/api/v1/chats/${chat.publicId}/turns/stream", """{"userInput":"이어 쓴다."}""", chat, authOf(member))

    private fun streamAsGuest(chat: StoryChat): String =
        stream("/api/v1/chats/${chat.publicId}/turns/stream", """{"userInput":"이어 쓴다."}""", chat, authOf(null))

    private fun regenerateAsGuest(chat: StoryChat, turnId: Long): String =
        stream("/api/v1/chats/${chat.publicId}/turns/regenerate/stream", """{"turnId":$turnId}""", chat, authOf(null))

    private fun stream(
        uri: String,
        json: String,
        chat: StoryChat,
        auth: Pair<String, String>,
    ): String {
        val body = restTestClient.post().uri(uri)
            .header(auth.first, auth.second)
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM)
            .body(json)
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .returnResult()
            .responseBody
            ?: error("스트리밍 응답 본문이 비어 있습니다.")
        generationStore.awaitGenerationReleased(chat.publicId.toString())
        return body
    }

    private fun requestChoices(chat: StoryChat, turnId: Long, member: User?): String {
        val auth = authOf(member)
        return restTestClient.post().uri("/api/v1/chats/${chat.publicId}/turns/$turnId/choices")
            .header(auth.first, auth.second)
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .returnResult()
            .responseBody
            ?: error("선택지 응답 본문이 비어 있습니다.")
    }

    // 회원은 토큰, 게스트는 기기 헤더로 요청한다.
    private fun authOf(member: User?): Pair<String, String> =
        if (member != null) "Authorization" to "Bearer ${jwtTokenProvider.issueAccessToken(member.publicId)}"
        else "X-Manyak-Device-Id" to DEVICE

    private fun refundCount(outcome: String): Double =
        meterRegistry.find(ChatService.METRIC_CHAT_TURN_REFUND).tag("outcome", outcome).counter()?.count() ?: 0.0

    companion object {
        const val DEVICE = "crisis-device"

        @Volatile var turnKind: ChatTurnKind = ChatTurnKind.CRISIS_NOTICE
        @Volatile var nextChoices: List<String> = emptyList()
        @Volatile var beforeReturn: () -> Unit = {}
        @Volatile var realtimeEnabled = false
        val choicesCalls = AtomicInteger(0)

        private val fakeAi = object : ChatTurnAiClient {
            override fun streamTurn(
                request: ChatTurnAiRequest,
                traceLink: AiTraceLink,
                deadline: java.time.Instant?,
                onCharacterImage: (ChatCharacterImageEvent) -> Unit,
                onToken: (String) -> Unit,
            ): ChatTurnAiResult {
                // 위기 안내 턴은 AI가 실시간 이미지를 만들지 않으므로 슬롯을 받아도 마커를 싣지 않는다.
                val output = if (turnKind == ChatTurnKind.CRISIS_NOTICE) "안전 안내 본문" else "이야기 본문"
                onToken(output)
                beforeReturn()
                return ChatTurnAiResult(aiOutput = output, choices = emptyList(), turnKind = turnKind)
            }

            override fun generateChoices(request: ChatTurnAiRequest, aiOutput: String, traceLink: AiTraceLink): ChatChoicesResult {
                choicesCalls.incrementAndGet()
                return ChatChoicesResult(choices = nextChoices)
            }
        }

        private val fakeImageStorage = object : UploadedImageStorage {
            override fun isEnabled() = realtimeEnabled
            override fun serveUrlOf(objectKey: String) = "https://cdn.test/$objectKey"
            override fun presignPut(objectKey: String, contentType: String, contentLength: Long, expiresIn: Duration): String? = null
            override fun presignRealtimeImage(objectKey: String, expiresIn: Duration) = "https://s3.test/$objectKey"
            override fun head(objectKey: String): UploadedObject? = null
        }
    }
}
