package com.knk.manyak.chat.share

import com.knk.manyak.chat.dto.ChatShareReviewRule
import com.knk.manyak.chat.dto.ChatShareReviewStatus
import com.knk.manyak.chat.dto.MessageRole
import com.knk.manyak.chat.entity.StoryChat
import com.knk.manyak.chat.entity.StoryChatShare
import com.knk.manyak.chat.entity.StoryMessage
import com.knk.manyak.chat.repository.StoryChatRepository
import com.knk.manyak.chat.repository.StoryChatShareRepository
import com.knk.manyak.chat.repository.StoryMessageRepository
import com.knk.manyak.chat.service.ChatQueryService
import com.knk.manyak.chat.service.ChatTurnPersister
import com.knk.manyak.chat.service.GenerationStartState
import com.knk.manyak.chat.service.TurnJudgmentSource
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.entity.StoryStartSetting
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.story.repository.StoryStartSettingRepository
import com.knk.manyak.story.submission.SubmissionRetryPolicy
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.client.RestTestClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * 채팅 공유 검수(KNK-2500, CHAT BACKEND 4-1-9, 4-1-10, 5-5 공유 검수와 공유 실시간 이미지).
 *
 * 검수 클라이언트는 테스트마다 람다로 바꿔 끼운다. 선점은 실제 저장소([ChatShareReviewStore])로 하고 반영은 실제 트랜잭션 빈으로 한다.
 */
class ChatShareReviewIntegrationTests : IntegrationTest() {
    @Autowired private lateinit var heldNotifier: SlackChatShareReviewHeldNotifier
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var store: ChatShareReviewStore
    @Autowired private lateinit var transactions: ChatShareReviewTransactions
    @Autowired private lateinit var queries: ChatQueryService
    @Autowired private lateinit var persister: ChatTurnPersister
    @Autowired private lateinit var retries: SubmissionRetryPolicy
    @Autowired private lateinit var shares: StoryChatShareRepository
    @Autowired private lateinit var chats: StoryChatRepository
    @Autowired private lateinit var messages: StoryMessageRepository
    @Autowired private lateinit var stories: StoryRepository
    @Autowired private lateinit var startSettings: StoryStartSettingRepository
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var tx: TransactionTemplate
    @Autowired private lateinit var databaseCleaner: DatabaseCleaner

    private val calls = AtomicInteger()
    private val sent = mutableListOf<ChatShareModerationRequest>()

    @BeforeEach
    fun setUp() {
        databaseCleaner.cleanAll()
    }

    private fun reviewer(answer: (ChatShareModerationRequest) -> ChatShareModerationResult) =
        ChatShareReviewer(transactions, queries, ChatShareModerationClient { request ->
            calls.incrementAndGet()
            sent += request
            answer(request)
        })

    private val approve by lazy { reviewer { ChatShareModerationResult("APPROVED") } }

    private fun runPending(reviewer: ChatShareReviewer) =
        store.claim(Instant.now(), Duration.ofMinutes(5), 100).forEach(reviewer::run)

    private fun share(id: Long): StoryChatShare = shares.findById(id).orElseThrow()

    private fun view(share: StoryChatShare) = client.get().uri("/api/v1/shares/${share.publicId}").exchange()

    @Test
    fun `발급 직후는 404이고 승인하면 200이며 해시를 남긴다`() {
        val f = seed(turns = 2)
        val issued = issue(f.chat)
        assertThat(issued.reviewStatus).isEqualTo(ChatShareReviewStatus.PENDING)
        view(issued).expectStatus().isNotFound

        runPending(approve)

        val approved = share(issued.id)
        assertThat(approved.reviewStatus).isEqualTo(ChatShareReviewStatus.APPROVED)
        assertThat(approved.reviewedHash).hasSize(64)
        assertThat(approved.reviewAttempt).isEqualTo(1)
        view(approved).expectStatus().isOk.expectBody().jsonPath("$.turns.length()").isEqualTo(2)
        // 열람 응답과 같은 글을 보낸다(로그인하지 않은 열람자 기준).
        val request = sent.single()
        assertThat(request.shareId).isEqualTo(issued.publicId)
        assertThat(request.storyTitle).isEqualTo("검수 스토리")
        assertThat(request.prologue).isEqualTo("프롤로그")
        assertThat(request.turns.map { it.userInput }).containsExactly("입력 1", "입력 2")
    }

    @Test
    fun `내용 반려는 404로 닫고 규칙 코드와 경로만 남긴다`() {
        val f = seed(turns = 1)
        val issued = issue(f.chat)

        runPending(reviewer {
            ChatShareModerationResult("REJECTED", listOf(ChatShareModerationIssue("turns[0].aiOutput", "TEXT", "DRUGS", "사용자 글 인용")))
        })

        val rejected = share(issued.id)
        assertThat(rejected.reviewStatus).isEqualTo(ChatShareReviewStatus.REJECTED)
        assertThat(rejected.reviewRules).containsExactly(ChatShareReviewRule("turns[0].aiOutput", "DRUGS"))
        assertThat(jdbc.queryForObject("SELECT CAST(review_rules AS VARCHAR) FROM story_chat_shares WHERE id = ?", String::class.java, issued.id))
            .doesNotContain("사용자 글 인용")
        view(rejected).expectStatus().isNotFound
    }

    @Test
    fun `MODEL_CALL_FAILED와 일시 실패는 1분과 5분 뒤 재시도하고 그 뒤 보류한다`() {
        val f = seed(turns = 1)
        val issued = issue(f.chat)
        val failing = reviewer { ChatShareModerationResult("REJECTED", errorCode = "MODEL_CALL_FAILED") }
        val unavailable = reviewer { throw ChatShareModerationException(transient = true, code = "HTTP_503") }

        val before = Instant.now()
        runPending(failing)
        var row = share(issued.id)
        assertThat(row.reviewStatus).isEqualTo(ChatShareReviewStatus.PENDING)
        assertThat(row.reviewRetryCount).isEqualTo(1)
        assertThat(row.reviewNextAttemptAt).isAfterOrEqualTo(before.plus(retries.delays[0]))
        // 재시도 시각 전에는 선점되지 않는다.
        assertThat(store.claim(Instant.now(), Duration.ofMinutes(5), 10)).isEmpty()

        dueNow(issued.id)
        runPending(unavailable)
        row = share(issued.id)
        assertThat(row.reviewRetryCount).isEqualTo(2)
        assertThat(row.reviewErrorCode).isEqualTo("HTTP_503")

        dueNow(issued.id)
        runPending(failing)
        row = share(issued.id)
        assertThat(row.reviewStatus).isEqualTo(ChatShareReviewStatus.PENDING)
        assertThat(row.reviewHeldAt).isNotNull()
        assertThat(row.reviewErrorCode).isEqualTo("MODEL_CALL_FAILED")
        assertThat(store.claim(Instant.now().plus(Duration.ofHours(1)), Duration.ofMinutes(5), 10)).isEmpty()
        view(row).expectStatus().isNotFound
    }

    @Test
    fun `경로가 없는 이전 AI의 404는 재시도 뒤 보류로 닫힌 채 둔다`() {
        val issued = issue(seed(turns = 1).chat)
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(MockResponse().setResponseCode(404)) }
            val oldAi = ChatShareReviewer(transactions, queries, RestChatShareModerationClient(server.url("/").toString(), Duration.ofSeconds(180)))

            runPending(oldAi)
            assertThat(share(issued.id).reviewStatus).isEqualTo(ChatShareReviewStatus.PENDING)
            assertThat(share(issued.id).reviewRetryCount).isEqualTo(1)
            view(share(issued.id)).expectStatus().isNotFound
            dueNow(issued.id)
            runPending(oldAi)
            dueNow(issued.id)
            runPending(oldAi)

            val row = share(issued.id)
            assertThat(server.requestCount).isEqualTo(3)
            assertThat(row.reviewStatus).isEqualTo(ChatShareReviewStatus.PENDING)
            assertThat(row.reviewHeldAt).isNotNull()
            assertThat(row.reviewErrorCode).isEqualTo("HTTP_404")
            view(row).expectStatus().isNotFound
            // 보류 알림에는 공유 토큰(public_id) 대신 공유 행 내부 ID와 원인 코드만 싣는다.
            val text = heldNotifier.text(ChatShareReviewHeld(row.id, "HTTP_404", 3))
            assertThat(text).contains("공유 행 ${row.id}", "HTTP_404").doesNotContain(row.publicId.toString())
        }
    }

    @Test
    fun `INPUT_TOO_LARGE와 422는 재시도 없이 FAILED로 닫는다`() {
        val a = issue(seed(turns = 1).chat)
        val b = issue(seed(turns = 1).chat)
        runPending(reviewer { request ->
            if (request.shareId == a.publicId) ChatShareModerationResult("REJECTED", errorCode = "INPUT_TOO_LARGE")
            else throw ChatShareModerationException(transient = false, code = "HTTP_422")
        })
        assertThat(share(a.id).reviewStatus).isEqualTo(ChatShareReviewStatus.FAILED)
        assertThat(share(a.id).reviewErrorCode).isEqualTo("INPUT_TOO_LARGE")
        assertThat(share(b.id).reviewStatus).isEqualTo(ChatShareReviewStatus.FAILED)
        assertThat(share(b.id).reviewNextAttemptAt).isNull()
    }

    @Test
    fun `서버가 센 글이 250000자를 넘으면 AI를 부르지 않고 FAILED로 닫는다`() {
        val f = seed(turns = 1, aiOutput = "가".repeat(250_001))
        val issued = issue(f.chat)

        runPending(approve)

        assertThat(calls.get()).isZero()
        assertThat(share(issued.id).reviewStatus).isEqualTo(ChatShareReviewStatus.FAILED)
        assertThat(share(issued.id).reviewErrorCode).isEqualTo("INPUT_TOO_LARGE")
    }

    @Test
    fun `원본 채팅이 삭제됐으면 AI를 부르지 않고 CHAT_DELETED로 닫는다`() {
        val f = seed(turns = 1)
        val issued = issue(f.chat)
        val chat = chats.findById(f.chat.id).orElseThrow()
        chat.deletedAt = Instant.now()
        chats.save(chat)

        runPending(approve)

        assertThat(calls.get()).isZero()
        assertThat(share(issued.id).reviewStatus).isEqualTo(ChatShareReviewStatus.FAILED)
        assertThat(share(issued.id).reviewErrorCode).isEqualTo("CHAT_DELETED")
    }

    @Test
    fun `0턴 공유도 제목과 프롤로그로 검수한다`() {
        val issued = issue(seed(turns = 0).chat)
        runPending(approve)
        assertThat(sent.single().turns).isEmpty()
        view(share(issued.id)).expectStatus().isOk.expectBody().jsonPath("$.turns.length()").isEqualTo(0)
    }

    @Test
    fun `승인 뒤 범위 안 턴을 재생성하면 범위에 포함한 공유만 다시 PENDING이 되어 닫힌다`() {
        val f = seed(turns = 2)
        val earlier = shares.save(StoryChatShare(chatId = f.chat.id, turnCutoff = 1))
        val covering = issue(f.chat)
        runPending(approve)
        view(share(covering.id)).expectStatus().isOk

        persister.regenerateLastTurn(f.chat.id, f.assistantIds.last(), "새 응답", emptyList(),
            GenerationStartState(f.assistantIds.last(), 0), "LITE")

        val reopened = share(covering.id)
        assertThat(reopened.reviewStatus).isEqualTo(ChatShareReviewStatus.PENDING)
        assertThat(reopened.reviewAttempt).isEqualTo(2)
        assertThat(reopened.reviewedHash).isNull()
        assertThat(share(earlier.id).reviewStatus).isEqualTo(ChatShareReviewStatus.APPROVED)
        view(reopened).expectStatus().isNotFound

        runPending(approve)
        view(share(covering.id)).expectStatus().isOk.expectBody().jsonPath("$.turns[1].aiOutput").isEqualTo("새 응답")
    }

    @Test
    fun `입력 수정은 수정한 턴부터 범위에 포함한 공유를 다시 PENDING으로 돌린다`() {
        val f = seed(turns = 2)
        val first = shares.save(StoryChatShare(chatId = f.chat.id, turnCutoff = 1))
        val second = issue(f.chat)
        runPending(approve)

        persister.persistTurn(f.chat.id, "고친 입력", "고친 응답", emptyList(), judgmentSource = TurnJudgmentSource(),
            expectedState = GenerationStartState(f.assistantIds.last(), 0), billingModelCode = "LITE", editTurnId = f.assistantIds.last())

        assertThat(share(first.id).reviewStatus).isEqualTo(ChatShareReviewStatus.APPROVED)
        assertThat(share(second.id).reviewStatus).isEqualTo(ChatShareReviewStatus.PENDING)
    }

    @Test
    fun `되돌림 뒤 도착한 앞 회차 결과는 버린다`() {
        val f = seed(turns = 1)
        val issued = issue(f.chat)
        val claimed = store.claim(Instant.now(), Duration.ofMinutes(5), 10).single()
        tx.executeWithoutResult { shares.reopenReviewFrom(f.chat.id, 1) }

        transactions.approve(claimed.id, claimed.attempt, "0".repeat(64))

        val row = share(issued.id)
        assertThat(row.reviewStatus).isEqualTo(ChatShareReviewStatus.PENDING)
        assertThat(row.reviewedHash).isNull()
        // 늦은 결과가 실행 중에 도착해도 회차가 달라 AI를 부르지 않는다.
        approve.run(claimed)
        assertThat(calls.get()).isZero()
    }

    @Test
    fun `승인 뒤 되돌림 없이 턴이 바뀌면 해시가 달라 404다`() {
        val f = seed(turns = 1)
        val issued = issue(f.chat)
        runPending(approve)
        val assistant = messages.findById(f.assistantIds.single()).orElseThrow()
        assistant.content = "몰래 바꾼 응답"
        messages.save(assistant)

        view(share(issued.id)).expectStatus().isNotFound
    }

    @Test
    fun `실시간 이미지 마커는 열람과 검수 요청에서 빠지고 인물 이미지 마커는 남는다`() {
        val output = "장면\n[[https://cdn.test/chat-images/c/1-a.webp]]\n[[https://cdn.test/characters/a.webp]]"
        val f = seed(turns = 1, aiOutput = output)
        val issued = issue(f.chat)
        runPending(approve)

        val expected = "장면\n[[https://cdn.test/characters/a.webp]]"
        assertThat(sent.single().turns.single().aiOutput).isEqualTo(expected)
        view(share(issued.id)).expectStatus().isOk.expectBody().jsonPath("$.turns[0].aiOutput").isEqualTo(expected)
    }

    @Test
    fun `두 폴러가 동시에 선점해도 한 폴러만 AI를 부른다`() {
        val issued = issue(seed(turns = 1).chat)
        val ready = java.util.concurrent.CyclicBarrier(2)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val now = Instant.now()
            val futures = List(2) {
                pool.submit<Unit> {
                    ready.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    store.claim(now, Duration.ofSeconds(300), 10).forEach(approve::run)
                }
            }
            futures.forEach { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertThat(calls.get()).isEqualTo(1)
        assertThat(share(issued.id).reviewStatus).isEqualTo(ChatShareReviewStatus.APPROVED)
        assertThat(share(issued.id).reviewAttempt).isEqualTo(1)
    }

    @Test
    fun `임대 300초 전에는 건너뛰고 만료 뒤에는 새 회차로 한 번 부르며 앞 회차 결과는 버린다`() {
        val issued = issue(seed(turns = 1).chat)
        val lease = Duration.ofSeconds(300)
        val t0 = Instant.now()
        val first = store.claim(t0, lease, 10).single()
        // 앞 실행이 끝나지 않은 채(파드 종료 등) 임대가 살아 있으면 다른 폴러는 건너뛴다.
        assertThat(store.claim(t0.plusSeconds(299), lease, 10)).isEmpty()

        val second = store.claim(t0.plusSeconds(301), lease, 10).single()
        assertThat(second.attempt).isEqualTo(first.attempt + 1)
        approve.run(second)
        assertThat(calls.get()).isEqualTo(1)

        // 앞 회차의 늦은 결과는 회차가 달라 버린다.
        transactions.reject(first.id, first.attempt, listOf(ChatShareReviewRule("turns[0].aiOutput", "DRUGS")))
        approve.run(first)
        assertThat(calls.get()).isEqualTo(1)
        assertThat(share(issued.id).reviewStatus).isEqualTo(ChatShareReviewStatus.APPROVED)
        assertThat(share(issued.id).reviewAttempt).isEqualTo(second.attempt)
    }

    private fun dueNow(id: Long) {
        jdbc.update("UPDATE story_chat_shares SET review_next_attempt_at = ? WHERE id = ?", java.sql.Timestamp.from(Instant.now().minusSeconds(1)), id)
    }

    private fun issue(chat: StoryChat): StoryChatShare {
        client.post().uri("/api/v1/chats/${chat.publicId}/shares").exchange().expectStatus().isCreated
        val current = chats.findById(chat.id).orElseThrow().currentTurn
        return shares.findByChatIdAndTurnCutoff(chat.id, current)!!
    }

    private data class Fixture(val chat: StoryChat, val assistantIds: List<Long>)

    private fun seed(turns: Int, aiOutput: String? = null): Fixture {
        val story = stories.save(Story(title = "검수 스토리"))
        val start = startSettings.save(StoryStartSetting(story = story, name = "시작", prologue = "프롤로그", startSituation = "상황"))
        val chat = chats.save(StoryChat(storyId = story.id, startSettingId = start.id, currentTurn = turns))
        var order = 0
        val ids = (1..turns).map { turn ->
            messages.save(StoryMessage(chatId = chat.id, role = MessageRole.USER, content = "입력 $turn", messageOrder = ++order))
            messages.save(StoryMessage(chatId = chat.id, role = MessageRole.ASSISTANT, content = aiOutput ?: "응답 $turn", messageOrder = ++order)).id
        }
        return Fixture(chat, ids)
    }
}
