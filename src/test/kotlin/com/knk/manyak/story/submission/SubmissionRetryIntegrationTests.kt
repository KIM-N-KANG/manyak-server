package com.knk.manyak.story.submission

import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.story.dto.UpdateStoryRequest
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.test.context.event.ApplicationEvents
import java.time.Duration
import java.time.Instant

@RecordApplicationEvents
class SubmissionRetryIntegrationTests : IntegrationTest() {
    @Autowired lateinit var users: UserRepository
    @Autowired lateinit var stories: StoryRepository
    @Autowired lateinit var rows: StorySubmissionRepository
    @Autowired lateinit var service: StorySubmissionService
    @Autowired lateinit var transactions: SubmissionTransactions
    @Autowired lateinit var claims: SubmissionClaimStore
    @Autowired lateinit var cleaner: DatabaseCleaner
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var events: ApplicationEvents
    @Autowired
    lateinit var notifier: SlackSubmissionHeldNotifier
    @Autowired lateinit var transactionManager: org.springframework.transaction.PlatformTransactionManager
    private val lease = Duration.ofSeconds(300)
    @Autowired lateinit var slack: com.knk.manyak.support.SlackCapture
    @BeforeEach fun clean() { cleaner.cleanAll(); slack.reset() }

    @Test
    fun `접수 요청의 플랫폼, 국가, 언어, 버전을 제출본에 저장하고 보류 알림 3줄이 그 값을 쓴다`() {
        val request = org.springframework.mock.web.MockHttpServletRequest().apply {
            addHeader("X-Manyak-Platform", "ios"); addHeader("X-Manyak-App-Version", "1.2.0")
            addHeader("X-Forwarded-For", com.knk.manyak.support.OpsSlackCaptureConfig.TEST_ADDRESS); addHeader("Accept-Language", "ko-KR")
        }
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
            org.springframework.web.context.request.ServletRequestAttributes(request),
        )
        val row = try { submit() } finally { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes() }
        val stored = jdbc.queryForMap(
            "select request_platform, request_country, request_language, request_app_version from story_submissions where id = ?", row.id,
        )
        assertEquals(listOf("ios", "NZ", "ko", "1.2.0"), stored.values.toList())

        var work = claims.claim(Instant.now(), lease, 1).single()
        repeat(3) { index ->
            transactions.fail(row.id, work.attempt, "MODEL_CALL_FAILED")
            if (index < 2) work = claims.claim(due(row.id), lease, 1).single()
        }

        assertEquals(
            "*⏸️ 검수 보류 수정 MODEL_CALL_FAILED* <@U000TEST1> <@U000TEST2>\n" +
                "시도 3회, iOS, NZ, ko, 1.2.0, <https://admin.test/moderation/submissions/${row.publicId}|관리자에서 보기>",
            slack.await("moderation").single(),
        )
        assertFalse(slack.texts("moderation").single().contains(com.knk.manyak.support.OpsSlackCaptureConfig.TEST_ADDRESS))
    }
    private fun submit(): StorySubmission {
        val user = users.save(User(nickname = "작가"))
        val story = stories.save(Story(userId = user.id, title = "원본"))
        service.update(story.publicId.toString(), UpdateStoryRequest(title = "수정"), user.id)
        return rows.findAll().single()
    }
    private fun result(code: String) = ModerationResult("REJECTED", emptyList(), code)
    private fun count(id: Long) = jdbc.queryForObject("select retry_count from story_submissions where id = ?", Int::class.java, id)
    private fun due(id: Long) = jdbc.queryForObject("select next_attempt_at from story_submissions where id = ?", java.sql.Timestamp::class.java, id)!!.toInstant()

    @ParameterizedTest @ValueSource(strings = ["MODEL_CALL_FAILED", "IMAGE_DOWNLOAD_FAILED", "MODERATION_UNAVAILABLE"])
    fun `일시 실패는 1분 5분 뒤 재시도하고 세번째 실패는 보류한다`(code: String) {
        val row = submit()
        var work = claims.claim(Instant.now(), lease, 1).single()
        repeat(3) { index ->
            val before = Instant.now()
            if (code == "MODERATION_UNAVAILABLE") transactions.fail(row.id, work.attempt, code)
            else transactions.finish(row.id, work.attempt, result(code))
            val saved = rows.findById(row.id).orElseThrow()
            assertEquals(SubmissionStatus.PENDING, saved.status)
            assertNull(saved.errorCode)
            assertNull(saved.decidedAt)
            assertEquals(minOf(index + 1, 2), count(row.id))
            // 같은 실행의 중복 실패·늦은 승인이 다음 회차를 바꾸면 안 된다.
            transactions.fail(row.id, work.attempt, code)
            transactions.finish(row.id, work.attempt, ModerationResult("APPROVED", emptyList(), null))
            assertEquals("원본", stories.findById(row.storyId!!).orElseThrow().title)
            if (index < 2) {
                val scheduled = due(row.id)
                val delay = if (index == 0) 60L else 300L
                assertFalse(scheduled.isBefore(before.plusSeconds(delay)))
                assertTrue(claims.claim(scheduled.minusMillis(1), lease, 1).isEmpty())
                work = claims.claim(scheduled, lease, 1).single()
            } else {
                assertNotNull(jdbc.queryForMap("select held_at from story_submissions where id = ?", row.id)["held_at"])
                assertEquals(code, jdbc.queryForMap("select hold_reason from story_submissions where id = ?", row.id)["hold_reason"])
                assertTrue(claims.claim(Instant.now().plusSeconds(86400), lease, 10).isEmpty())
                assertThrows(org.springframework.web.server.ResponseStatusException::class.java) {
                    service.update(stories.findById(row.storyId!!).orElseThrow().publicId.toString(), UpdateStoryRequest(title = "또 수정"), row.userId)
                }.also { assertEquals(409, it.statusCode.value()) }
                val body = service.get(row.publicId.toString(), row.userId)
                assertFalse(body.keys.any { it in setOf("heldAt", "holdReason", "retryCount", "nextAttemptAt") })
                val heldEvents = events.stream(SubmissionHeld::class.java).toList()
                assertEquals(1, heldEvents.size)
                assertEquals(SubmissionHeld(row.publicId, row.kind, code, 3), heldEvents.single())
                assertEquals(0L, events.stream(StoryModerationCompleted::class.java).count())
                service.delete(row.publicId.toString(), row.userId)
                assertFalse(rows.existsById(row.id))
            }
        }
    }

    @ParameterizedTest @ValueSource(strings = ["IMAGE_INVALID", "IMAGE_UNREADABLE", "APPLY_FAILED"])
    fun `사용자 수정과 적용 실패는 즉시 종료한다`(code: String) {
        val row = submit()
        transactions.fail(row.id, row.attempt, code)
        assertEquals(SubmissionStatus.FAILED, rows.findById(row.id).orElseThrow().status)
    }

    @Test fun `내용 위반이나 영구 이미지 오류가 섞이면 재시도하지 않는다`() {
        val row = submit()
        transactions.finish(row.id, row.attempt, result("IMAGE_DOWNLOAD_FAILED").copy(
            issues = listOf(ModerationIssue("title", "TEXT", "DRUGS", "사유"))))
        assertEquals(SubmissionStatus.FAILED, rows.findById(row.id).orElseThrow().status)
        service.delete(row.publicId.toString(), row.userId)
        val second = submit()
        transactions.finish(second.id, second.attempt, result("IMAGE_DOWNLOAD_FAILED").copy(
            imageErrors = listOf(ModerationImageError("thumbnailUrl", "IMAGE_UNREADABLE"))))
        assertEquals(SubmissionStatus.FAILED, rows.findById(second.id).orElseThrow().status)
    }
    @Test fun `재시도 승인과 사용자 재제출은 정상 종료 및 초기화를 따른다`() {
        val row = submit()
        transactions.fail(row.id, row.attempt, "MODERATION_UNAVAILABLE")
        assertEquals(SubmissionStatus.PENDING, rows.findById(row.id).orElseThrow().status)
        val next = claims.claim(due(row.id), lease, 1).single()
        transactions.finish(row.id, next.attempt, ModerationResult("REJECTED", listOf(ModerationIssue("title", "TEXT", "DRUGS", "사유")), null))
        service.update(stories.findById(row.storyId!!).orElseThrow().publicId.toString(), UpdateStoryRequest(title = "최종 수정"), row.userId)
        assertEquals(0, count(row.id))
        val reset = jdbc.queryForMap("select next_attempt_at, held_at, hold_reason, dispatched_at from story_submissions where id = ?", row.id)
        assertTrue(reset.values.all { it == null })
        val final = claims.claim(Instant.now(), lease, 1).single()
        transactions.finish(row.id, next.attempt, ModerationResult("APPROVED", emptyList(), null))
        assertEquals("원본", stories.findById(row.storyId!!).orElseThrow().title)
        transactions.finish(row.id, final.attempt, ModerationResult("APPROVED", emptyList(), null))
        assertEquals("최종 수정", stories.findById(row.storyId!!).orElseThrow().title)
        assertEquals(SubmissionStatus.APPROVED, rows.findById(row.id).orElseThrow().status)
    }

    @Test fun `보류 알림은 커밋 때만 한번 보내고 롤백에는 보내지 않는다`() {
        val row = submit()
        jdbc.update("update story_submissions set retry_count = 2 where id = ?", row.id)
        val tx = org.springframework.transaction.support.TransactionTemplate(transactionManager)
        tx.executeWithoutResult { status ->
            transactions.fail(row.id, row.attempt, "MODERATION_UNAVAILABLE")
            org.mockito.Mockito.verifyNoInteractions(notifier)
            status.setRollbackOnly()
        }
        org.mockito.Mockito.verifyNoInteractions(notifier)
        assertNull(rows.findById(row.id).orElseThrow().heldAt)
        transactions.fail(row.id, row.attempt, "MODERATION_UNAVAILABLE")
        transactions.fail(row.id, row.attempt, "MODERATION_UNAVAILABLE")
        org.mockito.Mockito.verify(notifier, org.mockito.Mockito.times(1)).onHeld(SubmissionHeld(row.publicId, row.kind, "MODERATION_UNAVAILABLE", 3))
    }

    @Autowired lateinit var images: SubmissionImages

    @Test fun `형식 오류에 위반 항목이 보이면 실행기는 실패로 확정하고 재시도하지 않는다`() {
        val row = submit()
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.enqueue(okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"issues":[{"path":"title","type":"TEXT","rule":"DRUGS","reason":"사유"}]}"""))
            val client = RestStoryModerationClient(server.url("/").toString(), Duration.ofSeconds(180))
            SubmissionExecutor(transactions, client, images).run(SubmissionRequested(row.id, row.attempt))
        }
        val saved = rows.findById(row.id).orElseThrow()
        assertEquals(SubmissionStatus.FAILED, saved.status)
        assertEquals("MODERATION_UNAVAILABLE", saved.errorCode)
        assertEquals(0, saved.retryCount)
        assertNull(saved.nextAttemptAt)
        assertNotNull(saved.decidedAt)
        assertTrue(saved.issues.isEmpty())
        assertTrue(saved.imageErrors.isEmpty())
        assertEquals("원본", stories.findById(row.storyId!!).orElseThrow().title)
        assertEquals(1, events.stream(StoryModerationCompleted::class.java).count())
    }

    @Test fun `재시도 간격은 두 양수만 허용하며 설정값을 사용한다`() {
        assertEquals(listOf(Duration.ofSeconds(2), Duration.ofSeconds(7)), SubmissionRetryPolicy("2s,7s").delays)
        listOf("1m", "1m,5m,10m", "0s,1m", "-1s,1m").forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { SubmissionRetryPolicy(value) }
        }
    }

}
