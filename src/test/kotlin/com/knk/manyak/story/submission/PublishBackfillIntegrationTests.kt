package com.knk.manyak.story.submission

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.story.dto.PublishReviewGate
import com.knk.manyak.story.dto.PublishReviewStatus
import com.knk.manyak.story.dto.StoryCreationSessionStatus
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.entity.StoryCreationSession
import com.knk.manyak.story.repository.StoryCreationSessionRepository
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.MockedBoundaryIntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 기존 간편 제작 공개본 일괄 검수(KNK-2479, MODERATION 4-1-15, 5-5-12). 채우기 작업은 설정을 바꿔 가며 직접 만든다. */
@RecordApplicationEvents
class PublishBackfillIntegrationTests : MockedBoundaryIntegrationTest() {
    @Autowired lateinit var users: UserRepository
    @Autowired lateinit var sessions: StoryCreationSessionRepository
    @Autowired lateinit var stories: StoryRepository
    @Autowired lateinit var rows: StorySubmissionRepository
    @Autowired lateinit var store: PublishBackfillStore
    @Autowired lateinit var writer: PublishBackfillWriter
    @Autowired lateinit var transactions: SubmissionTransactions
    @Autowired lateinit var claims: SubmissionClaimStore
    @Autowired lateinit var cleaner: DatabaseCleaner
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var events: ApplicationEvents
    @Autowired lateinit var images: SubmissionImages
    @Autowired lateinit var dryRunInputs: PublishBackfillDryRunInputs
    @Autowired lateinit var forms: SubmissionFormAssembler
    @Autowired lateinit var mapper: tools.jackson.databind.ObjectMapper

    private val now = Instant.parse("2026-12-16T01:00:00Z")
    private val deadline = now.plus(Duration.ofHours(12))
    private val lease = Duration.ofSeconds(300)
    private val slackPosts = mutableListOf<String>()
    private val logs = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(PublishBackfillJob::class.java) as Logger
    private val dryRunLogger = LoggerFactory.getLogger(PublishBackfillDryRunner::class.java) as Logger

    @BeforeEach fun setUp() {
        cleaner.cleanAll()
        PublishReviewGate.enforced = true
        logs.start()
        logger.addAppender(logs)
        dryRunLogger.addAppender(logs)
    }
    @AfterEach fun tearDown() {
        PublishReviewGate.enforced = true
        logger.detachAppender(logs)
        dryRunLogger.detachAppender(logs)
    }

    /** [targetIds] 기본값은 호출 시점의 모든 스토리 공개 식별자다. 목록 제한이 없던 기존 시나리오를 그대로 둔다. */
    private fun settings(enabled: Boolean = true, maxPending: Int = 2, failureStreak: Int = 5, enqueueFailureLimit: Int = 20,
                         targetIds: String = stories.findAll().joinToString(",") { it.publicId.toString() }, dryRun: Boolean = false) =
        PublishBackfillSettings(enabled, maxPending, deadline.toString(), failureStreak, 4, Clock.fixed(now, ZoneOffset.UTC), enqueueFailureLimit,
            targetIds, dryRun)
    private val meters = io.micrometer.core.instrument.simple.SimpleMeterRegistry()
    /** dry run이 부르는 AI. 기본은 호출을 남기고 승인한다. */
    private val dryRunCalls = mutableListOf<tools.jackson.databind.JsonNode>()
    private var dryRunClient = StoryModerationClient { input -> dryRunCalls.add(input); ModerationResult("APPROVED", emptyList(), null) }
    private fun job(settings: PublishBackfillSettings = settings(), writer: PublishBackfillWriter = this.writer,
                    executor: java.util.concurrent.Executor = java.util.concurrent.Executor { it.run() }) = PublishBackfillJob(settings, store, writer,
        PublishBackfillPauseNotifier(OpsSlack({ _, text -> slackPosts.add(text) }, "https://admin.test"), "https://hooks.test/moderation"), meters,
        PublishBackfillDryRunner(dryRunInputs, { input -> dryRunClient.moderate(input) }, store, meters), executor)

    private fun member() = users.save(User(nickname = "작가", status = UserStatus.ACTIVE))

    /** 검수 없이 공개된 간편 제작 완성본. 공개 검수 도입 전의 데이터와 같다. */
    private fun simplePublic(owner: User?, title: String = "기존 공개본"): Story {
        val story = stories.save(Story(userId = owner?.id, title = title))
        sessions.save(StoryCreationSession(userId = owner?.id, status = StoryCreationSessionStatus.STORY_CREATED, storyId = story.id))
        return story
    }
    private fun reload(story: Story) = stories.findById(story.id).orElseThrow()
    private fun backfillRows() = rows.findAll().filter { it.backfill }
    /** 스토리의 가장 최근 공개 검수 행(상태 무관). 승인된 행은 감사용으로 남아 여럿일 수 있다(#641). */
    private fun publishRowOf(story: Story) = rows.findAll().filter { it.storyId == story.id && it.kind == SubmissionKind.PUBLISH }.maxByOrNull { it.id }
    private fun rowOf(story: Story) = publishRowOf(story)!!
    private fun messages(event: String) = logs.list.map { it.formattedMessage }.filter { it.startsWith(event) }
    /** [row]만 선점되도록 다른 대기 행의 임대를 잡아 둔 채 선점한다. */
    private fun claim(row: StorySubmission, at: Instant = Instant.now()): SubmissionRequested {
        jdbc.update("UPDATE story_submissions SET dispatched_at = CASE WHEN id = ? THEN NULL ELSE ? END WHERE status = 'PENDING'",
            row.id, Timestamp.from(at))
        return claims.claim(at, lease, 10).single { it.id == row.id }
    }
    private fun run(row: StorySubmission, result: ModerationResult) = transactions.finish(row.id, claim(row).attempt, result)

    /** 끝난 일괄 검수 행. [held]면 보류, 아니면 승인으로 [at]에 끝난다. */
    private fun ended(held: Boolean, at: Instant) {
        val story = simplePublic(null, "끝난 행")
        val row = rows.save(StorySubmission(userId = null, storyId = story.id, kind = SubmissionKind.PUBLISH, payload = "{}", backfill = true))
        if (held) jdbc.update("UPDATE story_submissions SET held_at = ?, hold_reason = 'MODEL_CALL_FAILED' WHERE id = ?", Timestamp.from(at), row.id)
        else jdbc.update("UPDATE story_submissions SET status = 'APPROVED', decided_at = ? WHERE id = ?", Timestamp.from(at), row.id)
    }

    @Test
    fun `대상은 검수받지 않은 간편 제작 공개본뿐이고 표시를 바꾸지 않아 공개가 유지된다`() {
        val owner = member()
        val target = simplePublic(owner)
        simplePublic(owner).also {
            rows.save(StorySubmission(userId = owner.id, storyId = it.id, kind = SubmissionKind.UPDATE, payload = "{}", status = SubmissionStatus.APPROVED))
        }
        stories.save(Story(userId = owner.id, title = "일반 제작본"))
        simplePublic(owner).also { jdbc.update("UPDATE stories SET taken_down_at = now(), takedown_reason = 'ETC' WHERE id = ?", it.id) }
        simplePublic(owner).also { jdbc.update("UPDATE stories SET visibility = 'PRIVATE' WHERE id = ?", it.id) }
        simplePublic(owner).also { jdbc.update("UPDATE stories SET deleted_at = now() WHERE id = ?", it.id) }
        simplePublic(owner).also { jdbc.update("UPDATE stories SET publish_review_status = 'PENDING' WHERE id = ?", it.id) }
        // 미승인(반려) 수정본이 있으면 미승인 유니크 인덱스 때문에 넣을 수 없어 뺀다(집계 쿼리 2).
        simplePublic(owner).also {
            rows.save(StorySubmission(userId = owner.id, storyId = it.id, kind = SubmissionKind.UPDATE, payload = "{}", status = SubmissionStatus.REJECTED))
        }

        val result = job(settings(maxPending = 3)).run(now)

        assertThat(result.inserted).isEqualTo(1)
        val row = backfillRows().single()
        assertThat(row.storyId).isEqualTo(target.id)
        assertThat(row.kind).isEqualTo(SubmissionKind.PUBLISH)
        assertThat(row.userId).isEqualTo(owner.id)
        assertThat(row.contentHash).hasSize(64)
        assertThat(reload(target).publishReviewStatus).isNull()
        assertThat(reload(target).isPubliclyListed()).isTrue()
        assertThat(messages("story_publish_backfill_enqueued")).containsExactly(
            "story_publish_backfill_enqueued inserted=1 skipped_conflict=0 pending_before=0")
        // 접수 로그(story_publish_review_requested)는 간편 제작 완성과 공개 전환에만 남는다.
        assertThat(events.stream(PublishReviewRequested::class.java).count()).isZero()
    }

    @Test
    fun `대기 중인 일괄 검수 행이 상한 미만일 때 차이만큼만 넣고 보류 행은 세지 않는다`() {
        val targets = (1..10).map { simplePublic(null, "대상 $it") }
        rows.save(StorySubmission(userId = null, storyId = targets[0].id, kind = SubmissionKind.PUBLISH, payload = "{}", backfill = true))
        ended(held = true, at = now.minusSeconds(60))

        val first = job().run(now)
        assertThat(first.inserted).isEqualTo(1)
        assertThat(first.pendingBefore).isEqualTo(1)
        assertThat(backfillRows().map { it.storyId }).contains(targets[1].id).doesNotContain(targets[2].id)

        val full = job().run(now)
        assertThat(full.state).isEqualTo(PublishBackfillState.FULL)
        assertThat(full.inserted).isZero()
    }

    @Test
    fun `대상이 없으면 소진 로그를 한 번 남기고 넣지 않는다`() {
        val job = job(settings(targetIds = validButAbsent))
        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.EXHAUSTED)
        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.EXHAUSTED)
        assertThat(backfillRows()).isEmpty()
        assertThat(messages("story_publish_backfill_exhausted")).containsExactly(
            "story_publish_backfill_exhausted inserted=0 skipped_conflict=0 pending_before=0")
    }

    @Test
    fun `최근 끝난 일괄 검수 행 N-1건만 보류면 계속 넣는다`() {
        ended(held = false, at = now.minusSeconds(600))
        (1..4).forEach { ended(held = true, at = now.minusSeconds(60L * it)) }
        val target = simplePublic(null)

        val result = job().run(now)

        assertThat(result.state).isEqualTo(PublishBackfillState.ENQUEUED)
        assertThat(rowOf(target).backfill).isTrue()
        assertThat(messages("story_publish_backfill_paused")).isEmpty()
        assertThat(slackPosts).isEmpty()
    }

    @Test
    fun `최근 끝난 일괄 검수 행 N건이 모두 보류면 멈추고 로그와 Slack을 한 번 남기며 해제하면 다시 넣는다`() {
        ended(held = false, at = now.minusSeconds(3600))
        (1..5).forEach { ended(held = true, at = now.minusSeconds(60L * it)) }
        val target = simplePublic(null)
        val job = job()

        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.PAUSED)
        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.PAUSED)
        // DB 상태로 판정하므로 재기동한 인스턴스도 멈춘다.
        assertThat(job().run(now).state).isEqualTo(PublishBackfillState.PAUSED)
        assertThat(publishRowOf(target)).isNull()
        assertThat(messages("story_publish_backfill_paused").distinct()).containsExactly(
            "story_publish_backfill_paused reason=CONSECUTIVE_FAILURES held_streak=5")
        assertThat(slackPosts.first()).startsWith("*일괄 검수 정지 연속 보류 5건*")

        // 관리자 해제는 행을 대기로 돌린다. 최근 끝난 5건에 승인 행이 들어와 조건이 풀린다.
        jdbc.update("UPDATE story_submissions SET held_at = NULL, hold_reason = NULL WHERE id = (SELECT MIN(id) FROM story_submissions WHERE held_at IS NOT NULL)")
        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.ENQUEUED)
        assertThat(rowOf(target).backfill).isTrue()
        assertThat(messages("story_publish_backfill_paused")).hasSize(2)
        assertThat(slackPosts).hasSize(2)
    }

    @Test
    fun `마감 직전까지는 넣고 마감부터는 넣지 않으며 정지 로그는 한 번이다`() {
        val first = simplePublic(null, "첫째")
        val job = job(settings(maxPending = 1))

        assertThat(job.run(deadline.minusMillis(1)).inserted).isEqualTo(1)
        val inserted = rowOf(first)
        simplePublic(null, "둘째")
        jdbc.update("UPDATE story_submissions SET status = 'APPROVED', decided_at = now() WHERE id = ?", inserted.id)

        assertThat(job.run(deadline).state).isEqualTo(PublishBackfillState.PAUSED)
        assertThat(job.run(deadline.plusSeconds(60)).state).isEqualTo(PublishBackfillState.PAUSED)
        assertThat(backfillRows()).hasSize(1)
        assertThat(messages("story_publish_backfill_paused")).containsExactly("story_publish_backfill_paused reason=DEADLINE held_streak=0")
        assertThat(slackPosts).isEmpty()
    }

    @Test
    fun `일괄 검수 설정이 꺼지면 넣지 않는다`() {
        simplePublic(null)
        assertThat(job(settings(enabled = false)).run(now).state).isEqualTo(PublishBackfillState.DISABLED)
        assertThat(backfillRows()).isEmpty()
    }

    @Test
    fun `실행 중 공개 검수 설정을 끄면 더 넣지 않고 이미 넣은 행은 끝까지 실행된다`() {
        val owner = member()
        val first = simplePublic(owner, "첫째")
        val second = simplePublic(owner, "둘째")
        val job = job()
        assertThat(job.run(now).inserted).isEqualTo(2)
        val third = simplePublic(owner, "셋째")
        jdbc.update("UPDATE story_submissions SET status = 'APPROVED', decided_at = now() WHERE story_id = ?", second.id)

        PublishReviewGate.enforced = false
        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.DISABLED)
        assertThat(publishRowOf(third)).isNull()

        // 이미 넣은 행은 설정과 무관하게 실행되고 반려면 비공개가 된다.
        run(rowOf(first), ModerationResult("REJECTED", listOf(ModerationIssue("title", "TEXT", "EXTREME_GORE", "잔혹")), null))
        assertThat(reload(first).visibility).isEqualTo(StoryVisibility.PRIVATE)
        assertThat(reload(first).publishReviewStatus).isEqualTo(PublishReviewStatus.REJECTED)
    }

    @Test
    fun `승인은 아무것도 바꾸지 않고 알리지 않으며 다음 주기 대상에서 빠진다`() {
        val owner = member()
        val story = simplePublic(owner)
        job().run(now)
        run(rowOf(story), ModerationResult("APPROVED", emptyList(), null))

        val approved = reload(story)
        assertThat(approved.publishReviewStatus).isNull()
        assertThat(approved.visibility).isEqualTo(StoryVisibility.PUBLIC)
        assertThat(approved.isPubliclyListed()).isTrue()
        assertThat(events.stream(StoryModerationCompleted::class.java).count()).isZero()
        assertThat(job().run(now).state).isEqualTo(PublishBackfillState.EXHAUSTED)
    }

    @Test
    fun `회원 소유 반려는 비공개와 완료 이벤트, 게스트 소유 반려는 알림 없이 비공개로 남는다`() {
        val owner = member()
        val owned = simplePublic(owner, "회원 소유")
        val guest = simplePublic(null, "게스트 소유")
        job().run(now)
        val rejection = ModerationResult("REJECTED", listOf(ModerationIssue("title", "TEXT", "EXTREME_GORE", "잔혹")), null)

        run(rowOf(owned), rejection)
        run(rowOf(guest), rejection)

        listOf(owned, guest).map(::reload).forEach {
            assertThat(it.publishReviewStatus).isEqualTo(PublishReviewStatus.REJECTED)
            assertThat(it.visibility).isEqualTo(StoryVisibility.PRIVATE)
            assertThat(it.isPubliclyListed()).isFalse()
        }
        val completed = events.stream(StoryModerationCompleted::class.java).toList()
        assertThat(completed).hasSize(1)
        assertThat(completed.single().userId).isEqualTo(owner.id)
        assertThat(completed.single().status).isEqualTo(SubmissionStatus.REJECTED)
    }

    @Test
    fun `최종 실패는 실패가 아니라 실패 코드로 보류되고 공개가 유지된다`() {
        val owner = member()
        val image = simplePublic(owner, "영구 이미지 오류")
        val format = simplePublic(owner, "형식 오류")
        val retried = simplePublic(null, "재시도 소진")
        job(settings(maxPending = 3)).run(now)

        run(rowOf(image), ModerationResult("REJECTED", emptyList(), "IMAGE_INVALID", listOf(ModerationImageError("thumbnailUrl", "IMAGE_INVALID"))))
        val formatWork = claim(rowOf(format))
        transactions.fail(formatWork.id, formatWork.attempt, "MODERATION_UNAVAILABLE", retryAllowed = false)
        val retriedRow = rowOf(retried)
        repeat(3) {
            val due = rows.findById(retriedRow.id).orElseThrow().nextAttemptAt ?: Instant.now()
            val work = claim(retriedRow, due)
            transactions.fail(retriedRow.id, work.attempt, "MODEL_CALL_FAILED")
        }

        mapOf(image to "IMAGE_INVALID", format to "MODERATION_UNAVAILABLE", retried to "MODEL_CALL_FAILED").forEach { (story, code) ->
            val row = rowOf(story)
            assertThat(row.status).isEqualTo(SubmissionStatus.PENDING)
            assertThat(row.heldAt).isNotNull()
            assertThat(row.holdReason).isEqualTo(code)
            assertThat(reload(story).publishReviewStatus).isNull()
            assertThat(reload(story).isPubliclyListed()).isTrue()
        }
        assertThat(events.stream(SubmissionHeld::class.java).toList().map { it.reason })
            .containsExactlyInAnyOrder("IMAGE_INVALID", "MODERATION_UNAVAILABLE", "MODEL_CALL_FAILED")
        assertThat(events.stream(StoryModerationCompleted::class.java).count()).isZero()
    }

    @Test
    fun `두 인스턴스가 같은 대상을 동시에 넣어도 한 행만 남고 주기는 예외 없이 끝난다`() {
        val target = simplePublic(null)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val results = (1..2).map { pool.submit<PublishBackfillRun> { start.await(); job().run(now) } }
        start.countDown()
        val runs = results.map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()

        assertThat(rows.findAll().filter { it.storyId == target.id }).hasSize(1)
        assertThat(runs.sumOf { it.inserted }).isEqualTo(1)
    }

    @Test
    fun `대상 확인 뒤 다른 인스턴스가 먼저 넣은 스토리는 충돌로 건너뛴다`() {
        val target = simplePublic(null)
        rows.save(StorySubmission(userId = null, storyId = target.id, kind = SubmissionKind.PUBLISH, payload = "{}", backfill = true,
            status = SubmissionStatus.APPROVED))
        assertThat(writer.enqueue(target.id, setOf(target.publicId))).isFalse()
        assertThat(rows.findAll().filter { it.storyId == target.id }).hasSize(1)
    }

    /** 실행기를 끝까지 돌린다. 재시도 예약이 있으면 그 시각에 다시 선점해 회차마다 같은 클라이언트를 부른다. */
    private fun execute(story: Story, client: StoryModerationClient, times: Int) {
        val row = rowOf(story)
        repeat(times) {
            val due = rows.findById(row.id).orElseThrow().nextAttemptAt ?: Instant.now()
            SubmissionExecutor(transactions, client, images).run(claim(row, due))
        }
    }

    @Test
    fun `실행기의 시간 초과, 예외, 모델 장애 응답, 형식 오류는 모두 반려가 아니라 보류로 끝나 공개가 유지된다`() {
        val owner = member()
        val timeout = simplePublic(owner, "시간 초과")
        val crash = simplePublic(owner, "예외")
        val model = simplePublic(null, "모델 장애")
        val format = simplePublic(null, "형식 오류")
        job(settings(maxPending = 3)).run(now)

        execute(timeout, { throw org.springframework.web.client.ResourceAccessException("timeout") }, 3)
        execute(crash, { throw IllegalStateException("boom") }, 3)
        execute(model, { ModerationResult("REJECTED", emptyList(), "MODEL_CALL_FAILED") }, 3)
        // 보류 행은 상한에 세지 않으므로 다음 주기에 넷째가 들어간다.
        job(settings(maxPending = 3)).run(now)
        // 위반 항목이 보이는 형식 오류는 일반 행이면 재시도 없이 실패로 끝난다.
        execute(format, { ModerationResult("SOMETHING", listOf(ModerationIssue("title", "TEXT", "DRUGS", "사유")), null) }, 1)

        mapOf(timeout to "MODERATION_UNAVAILABLE", crash to "MODERATION_UNAVAILABLE", model to "MODEL_CALL_FAILED", format to "MODERATION_UNAVAILABLE")
            .forEach { (story, code) ->
                val row = rowOf(story)
                assertThat(row.backfill).isTrue()
                assertThat(row.status).describedAs(story.title).isEqualTo(SubmissionStatus.PENDING)
                assertThat(row.heldAt).describedAs(story.title).isNotNull()
                assertThat(row.holdReason).describedAs(story.title).isEqualTo(code)
                assertThat(reload(story).publishReviewStatus).isNull()
                assertThat(reload(story).visibility).isEqualTo(StoryVisibility.PUBLIC)
                assertThat(reload(story).isPubliclyListed()).isTrue()
            }
        assertThat(events.stream(SubmissionHeld::class.java).count()).isEqualTo(4)
        assertThat(events.stream(SubmissionHeld::class.java).toList().map { it.kind }.distinct()).containsExactly(SubmissionKind.PUBLISH)
        assertThat(events.stream(StoryModerationCompleted::class.java).count()).isZero()
    }

    /** [broken]에 든 스토리만 [error]를 던지고 나머지는 실제로 넣는 작성기. 호출된 스토리 ID를 [calls]에 남긴다. */
    private fun failingWriter(broken: Set<Long>, calls: MutableList<Long> = mutableListOf(), error: () -> Exception): PublishBackfillWriter {
        val failing = org.mockito.Mockito.mock(PublishBackfillWriter::class.java)
        org.mockito.Mockito.doAnswer { call ->
            val id = call.getArgument<Long>(0)
            calls += id
            if (id in broken) throw error() else writer.enqueue(id, call.getArgument(1))
        }.`when`(failing).enqueue(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anySet())
        return failing
    }

    private fun failures(cause: String, error: String) =
        meters.find(PublishBackfillJob.ENQUEUE_FAILURES).tags("cause", cause, "error", error).counter()?.count() ?: 0.0

    @Test
    fun `데이터 원인 삽입 실패는 경고와 지표를 남기고 나머지를 넣으며 다음 주기에 그 스토리에서 멈추지 않는다`() {
        val first = simplePublic(null, "첫째")
        val broken = simplePublic(null, "폼 조립 실패")
        val third = simplePublic(null, "셋째")
        val fourth = simplePublic(null, "넷째")
        val failing = failingWriter(setOf(broken.id)) { PublishReviewFormUnavailableException() }
        val job = job(settings(maxPending = 3), failing)

        val run = job.run(now)

        assertThat(run.state).isEqualTo(PublishBackfillState.ENQUEUED)
        assertThat(run.inserted).isEqualTo(2)
        assertThat(run.failed).isEqualTo(1)
        assertThat(backfillRows().map { it.storyId }).containsExactlyInAnyOrder(first.id, third.id)
        assertThat(publishRowOf(broken)).isNull()
        assertThat(reload(broken).isPubliclyListed()).isTrue()
        val warning = logs.list.single { it.formattedMessage.startsWith("story_publish_backfill_enqueue_failed") }
        assertThat(warning.level).isEqualTo(ch.qos.logback.classic.Level.WARN)
        assertThat(warning.throwableProxy).isNull()
        assertThat(warning.formattedMessage).isEqualTo(
            "story_publish_backfill_enqueue_failed story_public_id=${broken.publicId} cause=data error=PublishReviewFormUnavailableException")
        assertThat(failures("data", "PublishReviewFormUnavailableException")).isEqualTo(1.0)
        assertThat(job.excludedStories).isEqualTo(1)

        // 두 행이 끝나 자리가 생겨도 실패한 스토리를 다시 고르지 않고 다음 대상으로 넘어간다.
        jdbc.update("UPDATE story_submissions SET status = 'APPROVED', decided_at = now() WHERE backfill = TRUE")
        val next = job.run(now)
        assertThat(next.inserted).isEqualTo(1)
        assertThat(next.failed).isZero()
        assertThat(rowOf(fourth).backfill).isTrue()
        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.EXHAUSTED)
        // 삽입 실패는 행이 없으므로 연속 실패 정지 판정(최근 끝나거나 보류된 행)에 들어가지 않는다.
        assertThat(messages("story_publish_backfill_paused")).isEmpty()

        // 재기동한 인스턴스는 한 번 다시 시도한다.
        val restarted = job(settings(maxPending = 3), failing).run(now)
        assertThat(restarted.failed).isEqualTo(1)
    }

    @Test
    fun `예상하지 못한 삽입 실패도 건너뛰되 메시지 없는 스택과 함께 ERROR로 남기고 지표 태그를 나눈다`() {
        val broken = simplePublic(null, "버그")
        val other = simplePublic(null, "정상")
        val job = job(settings(maxPending = 3), failingWriter(setOf(broken.id)) {
            IllegalStateException("사용자 입력 원문", RuntimeException("원인 원문"))
        })

        val run = job.run(now)

        assertThat(run.inserted).isEqualTo(1)
        assertThat(run.failed).isEqualTo(1)
        assertThat(rowOf(other).backfill).isTrue()
        val error = logs.list.single { it.formattedMessage.startsWith("story_publish_backfill_enqueue_failed") }
        assertThat(error.level).isEqualTo(ch.qos.logback.classic.Level.ERROR)
        assertThat(error.formattedMessage).isEqualTo(
            "story_publish_backfill_enqueue_failed story_public_id=${broken.publicId} cause=unexpected error=IllegalStateException")
        // 스택은 남기되 예외 메시지(스토리 내용이 섞일 수 있음)는 남기지 않는다. 원래 타입 이름이 메시지 자리에 오고 원인 사슬도 남는다.
        val trace = error.throwableProxy
        assertThat(trace.className).isEqualTo(PublishBackfillFailureTrace::class.java.name)
        assertThat(trace.message).isEqualTo("java.lang.IllegalStateException")
        assertThat(trace.stackTraceElementProxyArray.map { it.stackTraceElement.className }).contains(javaClass.name)
        assertThat(trace.cause.message).isEqualTo("java.lang.RuntimeException")
        assertThat(logs.list.map { it.formattedMessage }).noneMatch { it.contains("원문") }
        assertThat(failures("unexpected", "IllegalStateException")).isEqualTo(1.0)
        assertThat(failures("data", "IllegalStateException")).isZero()
    }

    @Test
    fun `삽입 실패가 상한에 닿으면 더 기억하지 않고 주기를 멈추며 이후 주기도 멈춰 있고 ERROR와 지표를 한 번 남긴다`() {
        val stories = (1..4).map { simplePublic(null, "실패 $it") }
        val calls = mutableListOf<Long>()
        val job = job(settings(maxPending = 3, enqueueFailureLimit = 2), failingWriter(stories.map { it.id }.toSet(), calls) { IllegalStateException("버그") })

        val run = job.run(now)

        // 두 번째 실패에서 상한에 닿아 셋째 대상은 시도하지 않는다.
        assertThat(run.state).isEqualTo(PublishBackfillState.PAUSED)
        assertThat(run.failed).isEqualTo(2)
        assertThat(calls).containsExactly(stories[0].id, stories[1].id)
        assertThat(job.excludedStories).isEqualTo(2)
        val paused = logs.list.single { it.formattedMessage.startsWith("story_publish_backfill_paused") }
        assertThat(paused.level).isEqualTo(ch.qos.logback.classic.Level.ERROR)
        assertThat(paused.formattedMessage).isEqualTo("story_publish_backfill_paused reason=ENQUEUE_FAILURE_LIMIT failed_stories=2 limit=2")
        assertThat(meters.counter(PublishBackfillJob.ENQUEUE_FAILURE_LIMIT_REACHED).count()).isEqualTo(1.0)
        // 연속 실패 정지 알림(Slack)과는 다른 정지다.
        assertThat(slackPosts).isEmpty()

        // 다음 주기도 같은 상태라 멈춰 있고 더 시도하지 않으며 로그와 지표를 다시 남기지 않는다.
        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.PAUSED)
        assertThat(calls).hasSize(2)
        assertThat(job.excludedStories).isEqualTo(2)
        assertThat(messages("story_publish_backfill_paused")).hasSize(1)
        assertThat(meters.counter(PublishBackfillJob.ENQUEUE_FAILURE_LIMIT_REACHED).count()).isEqualTo(1.0)
        assertThat(backfillRows()).isEmpty()
    }

    // ---- 대상 목록 제한과 dry run(KNK-2507) ----

    private val validButAbsent = "00000000-0000-4000-8000-000000000001"

    @Test
    fun `켜졌는데 대상 목록이 비었거나 형식이 틀리면 대상이 있어도 아무것도 넣지 않고 멈춘다`() {
        val target = simplePublic(null)
        val valid = target.publicId.toString()
        listOf("", "   ", "not-a-uuid", "$valid,not-a-uuid", "$valid,,$validButAbsent", "$valid,", "1-1-1-1-1").forEach { raw ->
            logs.list.clear()
            val job = job(settings(maxPending = 3, targetIds = raw))
            assertThat(job.run(now).state).describedAs(raw).isEqualTo(PublishBackfillState.PAUSED)
            assertThat(job.run(now).state).describedAs(raw).isEqualTo(PublishBackfillState.PAUSED)
            assertThat(backfillRows()).describedAs(raw).isEmpty()
            assertThat(messages("story_publish_backfill_paused")).describedAs(raw).containsExactly(
                "story_publish_backfill_paused reason=INVALID_TARGET_IDS")
            assertThat(logs.list.single { it.formattedMessage.startsWith("story_publish_backfill_paused") }.level)
                .isEqualTo(ch.qos.logback.classic.Level.ERROR)
            // dry run이어도 AI를 부르지 않는다.
            assertThat(job(settings(targetIds = raw, dryRun = true)).run(now).state).isEqualTo(PublishBackfillState.PAUSED)
        }
        assertThat(dryRunCalls).isEmpty()
        assertThat(reload(target).isPubliclyListed()).isTrue()
    }

    @Test
    fun `대상 목록 밖의 스토리는 대상 조건을 만족해도 넣지 않는다`() {
        val first = simplePublic(null, "목록 밖 1")
        val listed = simplePublic(null, "목록 안")
        val third = simplePublic(null, "목록 밖 2")
        val job = job(settings(maxPending = 3, targetIds = " ${listed.publicId} , $validButAbsent "))

        val result = job.run(now)

        assertThat(result.inserted).isEqualTo(1)
        assertThat(backfillRows().map { it.storyId }).containsExactly(listed.id)
        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.EXHAUSTED)
        assertThat(publishRowOf(first)).isNull()
        assertThat(publishRowOf(third)).isNull()
        // 행 잠금 뒤 재확인도 목록을 본다.
        assertThat(writer.enqueue(first.id, setOf(listed.publicId))).isFalse()
        assertThat(backfillRows()).hasSize(1)
    }

    @Test
    fun `dry run은 판정과 카테고리만 로그와 지표로 남기고 스토리, 제출본, 스냅샷, 알림을 바꾸지 않는다`() {
        val owner = member()
        val rejected = simplePublic(owner, "반려될 회원 스토리")
        val approved = simplePublic(null, "승인될 게스트 스토리")
        dryRunClient = StoryModerationClient { input ->
            dryRunCalls.add(input)
            if (input.path("storyId").asText() == rejected.publicId.toString()) ModerationResult("REJECTED", listOf(
                ModerationIssue("title", "TEXT", "DRUGS", "사유 문장 원문"),
                ModerationIssue("title", "TEXT", "DRUGS", "사유 문장 원문"),
                ModerationIssue("title", "TEXT", "EXTREME_GORE", "사유 문장 원문")), null)
            else ModerationResult("APPROVED", emptyList(), null)
        }
        val snapshotsBefore = jdbc.queryForObject("SELECT count(*) FROM story_public_snapshots", Int::class.java)
        val job = job(settings(maxPending = 3, dryRun = true))

        val result = job.run(now)

        assertThat(result.state).isEqualTo(PublishBackfillState.DRY_RUN)
        assertThat(result.dryRunStarted).isEqualTo(2)
        assertThat(result.inserted).isZero()
        assertThat(rows.findAll()).isEmpty()
        listOf(rejected, approved).forEach {
            assertThat(reload(it).visibility).isEqualTo(StoryVisibility.PUBLIC)
            assertThat(reload(it).publishReviewStatus).isNull()
            assertThat(reload(it).isPubliclyListed()).isTrue()
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_public_snapshots", Int::class.java)).isEqualTo(snapshotsBefore)
        assertThat(events.stream(StoryModerationCompleted::class.java).count()).isZero()
        assertThat(events.stream(PublishReviewCompleted::class.java).count()).isZero()
        assertThat(events.stream(PublishReviewRequested::class.java).count()).isZero()
        assertThat(events.stream(com.knk.manyak.story.event.StoryIndexRequestedEvent::class.java).count()).isZero()

        assertThat(messages("story_publish_backfill_dry_run ")).containsExactlyInAnyOrder(
            "story_publish_backfill_dry_run story_public_id=${rejected.publicId} decision=REJECTED rules=DRUGS,EXTREME_GORE error_code=- image_error_codes=-",
            "story_publish_backfill_dry_run story_public_id=${approved.publicId} decision=APPROVED rules=- error_code=- image_error_codes=-")
        assertThat(logs.list.map { it.formattedMessage }).noneMatch { it.contains("사유 문장") || it.contains("반려될 회원 스토리") }
        assertThat(meters.counter(PublishBackfillDryRunner.DRY_RUN, "decision", "REJECTED").count()).isEqualTo(1.0)
        assertThat(meters.counter(PublishBackfillDryRunner.DRY_RUN, "decision", "APPROVED").count()).isEqualTo(1.0)
        assertThat(meters.counter(PublishBackfillDryRunner.DRY_RUN_RULES, "rule", "DRUGS").count()).isEqualTo(1.0)
        assertThat(meters.counter(PublishBackfillDryRunner.DRY_RUN_RULES, "rule", "EXTREME_GORE").count()).isEqualTo(1.0)

        // 본 스토리는 다시 부르지 않고 소진을 한 번 남긴다.
        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.EXHAUSTED)
        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.EXHAUSTED)
        assertThat(dryRunCalls).hasSize(2)
        assertThat(messages("story_publish_backfill_exhausted")).hasSize(1)
    }

    @Test
    fun `dry run의 AI 입력은 같은 스토리의 일괄 검수 행이 실행기에서 보내는 입력과 같다`() {
        val target = simplePublic(member(), "같은 입력")
        job(settings(dryRun = true)).run(now)
        val dry = dryRunCalls.single() as tools.jackson.databind.node.ObjectNode
        assertThat(dry.path("storyId").asText()).isEqualTo(target.publicId.toString())
        assertThat(dry.path("submissionId").asText()).hasSize(36)

        job(settings()).run(now)
        val row = rowOf(target)
        val sent = images.prepare(SubmissionWork(mapper.readTree(row.inputForm), emptyMap(), row.publicId, target.publicId)) { _, _ -> null }!!
            as tools.jackson.databind.node.ObjectNode
        assertThat(dry.deepCopy().apply { remove("submissionId") }).isEqualTo(sent.deepCopy().apply { remove("submissionId") })
    }

    @Test
    fun `dry run 실패는 타입만 경고로 남기고 상태를 바꾸지 않으며 다시 부르지 않는다`() {
        val target = simplePublic(null)
        dryRunClient = StoryModerationClient { dryRunCalls.add(it); throw IllegalStateException("응답 본문 원문") }
        val job = job(settings(dryRun = true))

        job.run(now)

        assertThat(messages("story_publish_backfill_dry_run_failed")).containsExactly(
            "story_publish_backfill_dry_run_failed story_public_id=${target.publicId} error=IllegalStateException status=null")
        assertThat(logs.list.map { it.formattedMessage }).noneMatch { it.contains("응답 본문 원문") }
        assertThat(meters.counter(PublishBackfillDryRunner.DRY_RUN, "decision", "FAILED").count()).isEqualTo(1.0)
        assertThat(rows.findAll()).isEmpty()
        assertThat(reload(target).isPubliclyListed()).isTrue()
        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.EXHAUSTED)
        assertThat(dryRunCalls).hasSize(1)
    }

    @Test
    fun `dry run은 동시에 도는 호출을 상한 안으로 두고 슬롯이 없으면 다음 주기에 다시 고른다`() {
        (1..3).map { simplePublic(null, "대상 $it") }
        val queued = mutableListOf<Runnable>()
        val job = job(settings(maxPending = 2, dryRun = true), executor = java.util.concurrent.Executor { queued += it })

        assertThat(job.run(now).dryRunStarted).isEqualTo(2)
        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.FULL)
        queued.removeAt(0).run()
        assertThat(job.run(now).dryRunStarted).isEqualTo(1)
        queued.toList().forEach { it.run() }
        queued.clear()
        assertThat(job.run(now).state).isEqualTo(PublishBackfillState.EXHAUSTED)
        assertThat(dryRunCalls).hasSize(3)

        val rejecting = job(settings(dryRun = true), executor = java.util.concurrent.Executor {
            throw org.springframework.core.task.TaskRejectedException("full") })
        assertThat(rejecting.run(now).dryRunStarted).isZero()
        assertThat(rows.findAll()).isEmpty()
    }

    @Test
    fun `dry run은 기본 꺼짐이다`() {
        assertThat(settings().dryRun).isFalse()
    }
}
