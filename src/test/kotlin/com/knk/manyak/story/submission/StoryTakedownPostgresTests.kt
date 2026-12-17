package com.knk.manyak.story.submission

import com.knk.manyak.support.SharedPostgres
import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.push.outbox.PushOutboxRelay
import com.knk.manyak.push.outbox.PushPublisher
import com.knk.manyak.story.dto.UpdateStoryRequest
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.dto.StoryTakedownReason
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.repository.StoryRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.event.EventListener
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.sql.DataSource
import java.util.UUID

/** 기본 H2 격리 설정은 유지하고, 이 컨텍스트만 PostgreSQL(공유 컨테이너의 전용 DB)과 실제 서비스/JPA 잠금을 사용한다. */
@SpringBootTest(properties = ["spring.jpa.hibernate.ddl-auto=validate", "manyak.push.mode=remote"])
@Import(StoryTakedownPostgresConfig::class)
class StoryTakedownPostgresTests {
    class RecordedEvents {
        val notifications = CopyOnWriteArrayList<StoryTakenDown>()
        val records = CopyOnWriteArrayList<StoryTakenDownRecorded>()
        @EventListener fun notification(event: StoryTakenDown) { notifications.add(event) }
        @EventListener fun record(event: StoryTakenDownRecorded) { records.add(event) }
    }
    @Autowired lateinit var users: UserRepository
    @Autowired lateinit var stories: StoryRepository
    @Autowired lateinit var submissions: StorySubmissionRepository
    @Autowired lateinit var takedowns: StoryTakedownService
    @Autowired lateinit var updates: StorySubmissionService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var manager: PlatformTransactionManager
    @Autowired lateinit var events: RecordedEvents
    @MockitoBean lateinit var relay: PushOutboxRelay
    @MockitoBean lateinit var publisher: PushPublisher
    private lateinit var admin: User
    private lateinit var owner: User
    private lateinit var story: Story

    @BeforeEach fun setup() {
        jdbc.dataSource!!.connection.use { assertThat(it.metaData.databaseProductName).isEqualTo("PostgreSQL") }
        jdbc.execute("TRUNCATE users, push_outbox RESTART IDENTITY CASCADE")
        events.notifications.clear()
        events.records.clear()
        admin = users.save(User(nickname = "관리자"))
        jdbc.update("INSERT INTO admin_accounts(user_id, granted_at) VALUES (?, CURRENT_TIMESTAMP)", admin.id)
        owner = users.save(User(nickname = "작가", servicePushEnabled = false))
        story = stories.save(Story(userId = owner.id, title = "잠금 검증", visibility = StoryVisibility.PRIVATE))
    }

    @ParameterizedTest @ValueSource(booleans = [true, false])
    fun `공개 중단과 소유자 공개 전환은 어느 선행 순서에서도 교차 대기 없이 완료된다`(takedownFirst: Boolean) {
        val firstFinished = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        fun take() = try {
            org.slf4j.MDC.put("request_id", "postgres-takedown")
            org.slf4j.MDC.put("session_id", "postgres-session")
            takedowns.takeDown(admin.id, story.publicId, StoryTakedownRequest(StoryTakedownReason.ETC, "입력 사유", "내부 메모"))
        } finally { org.slf4j.MDC.clear() }
        fun publish() = updates.update(story.publicId.toString(), UpdateStoryRequest(visibility = StoryVisibility.PUBLIC), owner.id)
        try {
            val first = pool.submit<Any> {
                TransactionTemplate(manager).execute {
                    jdbc.execute("SET LOCAL lock_timeout = '5s'")
                    val result = if (takedownFirst) take() else publish()
                    firstFinished.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    result
                }
            }
            if (!firstFinished.await(10, TimeUnit.SECONDS)) first.get(1, TimeUnit.SECONDS)
            val second = pool.submit<Any> {
                secondStarted.countDown()
                TransactionTemplate(manager).execute {
                    jdbc.execute("SET LOCAL lock_timeout = '5s'")
                    if (takedownFirst) publish() else take()
                }
            }
            check(secondStarted.await(5, TimeUnit.SECONDS))
            assertThatThrownBy { second.get(200, TimeUnit.MILLISECONDS) }.isInstanceOf(TimeoutException::class.java)
            // 두 번째 트랜잭션이 PostgreSQL 행 잠금을 실제로 기다리는지 확인한다.
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).untilAsserted {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'", Long::class.java)).isEqualTo(1)
            }
            release.countDown()
            val firstResult = first.get(15, TimeUnit.SECONDS)
            val secondResult = second.get(15, TimeUnit.SECONDS)
            if (takedownFirst) assertThat(secondResult).isInstanceOf(SubmissionAccepted::class.java)
            else assertThat(firstResult).isNotInstanceOf(SubmissionAccepted::class.java)
        } finally { release.countDown(); pool.shutdownNow() }

        val saved = stories.findById(story.id).orElseThrow()
        assertThat(saved.visibility).isEqualTo(StoryVisibility.PRIVATE)
        assertThat(saved.takenDownAt).isNotNull()
        assertThat(saved.takedownReason).isEqualTo(StoryTakedownReason.ETC)
        assertThat(saved.takedownReasonDetail).isEqualTo("입력 사유")
        val rows = submissions.findAll()
        assertThat(rows).hasSize(if (takedownFirst) 1 else 0)
        if (takedownFirst) {
            assertThat(rows.single().status).isEqualTo(SubmissionStatus.PENDING)
            assertThat(rows.single().storyId).isEqualTo(story.id)
            assertThat(rows.single().kind).isEqualTo(SubmissionKind.UPDATE)
        }
        for (table in listOf("admin_audit_logs", "user_notifications", "push_outbox")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM $table", Long::class.java)).describedAs(table).isEqualTo(1)
        }
        assertThat(events.notifications).hasSize(1)
        assertThat(events.notifications.single().storyId).isEqualTo(story.publicId)
        assertThat(events.records).containsExactly(StoryTakenDownRecorded(story.publicId, StoryTakedownReason.ETC,
            if (takedownFirst) StoryVisibility.PRIVATE else StoryVisibility.PUBLIC, null, true))
    }

    /**
     * 작성자 차단의 실제 PostgreSQL 동작(MODERATION 5-5-14 저장소 제약, 5-2 경합, KNK-2476). `@SpringBootTest`를 새로 달 수 없어
     * (SpringBootTestBaseGuardTests 래칫) 이 컨텍스트를 함께 쓴다. 바깥 준비가 만든 [owner]와 [story]를 차단 대상으로 쓴다.
     */
    @org.junit.jupiter.api.Nested
    inner class AuthorBlocks {
        @Autowired lateinit var blockService: com.knk.manyak.story.block.AuthorBlockService
        @Autowired lateinit var withdrawals: com.knk.manyak.auth.service.UserWithdrawalService
        @Autowired lateinit var meters: io.micrometer.core.instrument.MeterRegistry
        private lateinit var blocker: User

        @BeforeEach fun publish() {
            jdbc.execute("TRUNCATE user_blocks")
            story.visibility = StoryVisibility.PUBLIC
            story.status = com.knk.manyak.story.dto.StoryStatus.PUBLISHED
            stories.save(story)
            blocker = users.save(User(nickname = "차단하는 회원"))
        }

        private fun rows() = jdbc.queryForObject("SELECT count(*) FROM user_blocks", Long::class.java)
        private fun insert(blockerId: Long, blockedId: Long, storyId: Long? = null) = jdbc.update(
            "INSERT INTO user_blocks(public_id, blocker_user_id, blocked_user_id, story_id) VALUES (?, ?, ?, ?)",
            java.util.UUID.randomUUID(), blockerId, blockedId, storyId,
        )
        private fun counted(outcome: String) =
            meters.find(com.knk.manyak.story.block.AuthorBlockService.METRIC).tag("outcome", outcome).counter()?.count() ?: 0.0

        /** [first]를 트랜잭션 안에서 실행하고 커밋을 미룬 채 [second]가 PostgreSQL 행 잠금을 기다리는지 본 뒤 커밋한다. */
        private fun <A, B> overlap(first: () -> A, second: () -> B): Pair<Result<A>, Result<B>> {
            val firstDone = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val a = pool.submit<A> {
                    TransactionTemplate(manager).execute {
                        jdbc.execute("SET LOCAL lock_timeout = '5s'")
                        first().also { firstDone.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
                    }
                }
                if (!firstDone.await(10, TimeUnit.SECONDS)) a.get(1, TimeUnit.SECONDS)
                val b = pool.submit<B> { second() }
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted {
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'", Long::class.java)).isEqualTo(1)
                }
                release.countDown()
                fun <T> outcome(f: java.util.concurrent.Future<T>) = runCatching { f.get(15, TimeUnit.SECONDS) }.recoverCatching { throw ((it as? java.util.concurrent.ExecutionException)?.cause ?: it) }
                return outcome(a) to outcome(b)
            } finally { release.countDown(); pool.shutdownNow() }
        }

        @org.junit.jupiter.api.Test fun `같은 쌍은 유니크 위반이고 같은 회원끼리는 체크 제약 위반이며 기준 스토리를 물리 삭제하면 NULL만 남는다`() {
            insert(blocker.id, owner.id, story.id)
            assertThatThrownBy { insert(blocker.id, owner.id) }.isInstanceOf(org.springframework.dao.DuplicateKeyException::class.java)
            assertThatThrownBy { insert(blocker.id, blocker.id) }.isInstanceOf(org.springframework.dao.DataIntegrityViolationException::class.java)
                .hasMessageContaining("ck_user_blocks_not_self")
            jdbc.update("DELETE FROM stories WHERE id = ?", story.id)
            assertThat(jdbc.queryForObject("SELECT story_id FROM user_blocks", Long::class.java)).isNull()
            assertThat(rows()).isEqualTo(1)
        }

        @org.junit.jupiter.api.Test fun `같은 쌍의 동시 차단은 늦은 쪽이 유니크 위반 뒤 기존 행을 다시 읽어 같은 항목으로 끝난다`() {
            val created = counted("created")
            val existing = counted("existing")
            val (first, second) = overlap(
                { blockService.block(story.publicId.toString(), blocker.id) },
                { blockService.block(story.publicId.toString(), blocker.id) },
            )
            assertThat(second.getOrThrow()).isEqualTo(first.getOrThrow())
            assertThat(rows()).isEqualTo(1)
            assertThat(counted("created")).isEqualTo(created + 1)
            assertThat(counted("existing")).isEqualTo(existing + 1)
        }

        @org.junit.jupiter.api.Test fun `PostgreSQL에서 쌍 유니크 위반만 쌍 충돌로 판정하고 공개 식별자 유니크와 외래 키 위반은 아니다`() {
            val first = java.util.UUID.randomUUID()
            jdbc.update("INSERT INTO user_blocks(public_id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", first, blocker.id, owner.id)
            fun violation(sql: String, vararg args: Any) = runCatching {
                TransactionTemplate(manager).execute { jdbc.update(sql, *args) }
            }.exceptionOrNull() as RuntimeException
            val pair = violation("INSERT INTO user_blocks(public_id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", java.util.UUID.randomUUID(), blocker.id, owner.id)
            val publicId = violation("INSERT INTO user_blocks(public_id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", first, owner.id, blocker.id)
            val foreignKey = violation("INSERT INTO user_blocks(public_id, blocker_user_id, blocked_user_id, story_id) VALUES (?, ?, ?, ?)", java.util.UUID.randomUUID(), owner.id, blocker.id, -1L)
            assertThat(com.knk.manyak.story.block.AuthorBlockService.isPairConflict(pair)).isTrue()
            assertThat(com.knk.manyak.story.block.AuthorBlockService.isPairConflict(publicId)).isFalse()
            assertThat(com.knk.manyak.story.block.AuthorBlockService.isPairConflict(foreignKey)).isFalse()
        }

        @org.junit.jupiter.api.Test fun `쌍 유니크가 아닌 무결성 위반은 그 사이 같은 쌍이 커밋돼 있어도 성공으로 덮지 않는다`() {
            // 삽입이 외래 키 위반으로 실패하기 직전에 다른 트랜잭션이 같은 쌍을 커밋하게 만든다. 트리거가 그 트랜잭션의 권고 잠금을 기다린 뒤 위반을 낸다.
            jdbc.execute("""
                CREATE OR REPLACE FUNCTION test_block_fk_violation() RETURNS trigger AS ${'$'}${'$'}
                BEGIN
                  IF NEW.story_id IS NOT NULL THEN
                    PERFORM pg_advisory_xact_lock_shared(2476);
                    RAISE EXCEPTION 'insert or update on table "user_blocks" violates foreign key constraint "user_blocks_story_id_fkey"'
                      USING ERRCODE = 'foreign_key_violation', CONSTRAINT = 'user_blocks_story_id_fkey';
                  END IF;
                  RETURN NEW;
                END ${'$'}${'$'} LANGUAGE plpgsql
            """.trimIndent())
            jdbc.execute("CREATE TRIGGER test_block_fk_violation BEFORE INSERT ON user_blocks FOR EACH ROW EXECUTE FUNCTION test_block_fk_violation()")
            try {
                val existing = counted("existing")
                val (_, blocked) = overlap(
                    {
                        jdbc.execute("SELECT pg_advisory_xact_lock(2476)")
                        jdbc.update("INSERT INTO user_blocks(public_id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", java.util.UUID.randomUUID(), blocker.id, owner.id)
                    },
                    { blockService.block(story.publicId.toString(), blocker.id) },
                )
                assertThat(blocked.exceptionOrNull()).isInstanceOf(org.springframework.dao.DataIntegrityViolationException::class.java)
                assertThat(com.knk.manyak.story.block.AuthorBlockService.isPairConflict(blocked.exceptionOrNull() as RuntimeException)).isFalse()
                assertThat(rows()).isEqualTo(1) // 같은 쌍은 다른 트랜잭션의 행으로 남아 있다.
                assertThat(counted("existing")).isEqualTo(existing)
            } finally {
                jdbc.execute("DROP TRIGGER IF EXISTS test_block_fk_violation ON user_blocks")
                jdbc.execute("DROP FUNCTION IF EXISTS test_block_fk_violation()")
            }
        }

        @org.junit.jupiter.api.Test fun `작성자 탈퇴가 커밋 전이면 차단은 회원 행 공유 잠금에서 기다렸다가 탈퇴를 보고 거절된다`() {
            val (withdrawn, blocked) = overlap(
                { withdrawals.withdraw(owner.id) },
                { blockService.block(story.publicId.toString(), blocker.id) },
            )
            withdrawn.getOrThrow()
            assertThat(blocked.exceptionOrNull()).isInstanceOfSatisfying(com.knk.manyak.global.error.CodedResponseStatusException::class.java) {
                assertThat(it.errorCode).isEqualTo("AUTHOR_NOT_BLOCKABLE")
            }
            assertThat(rows()).isZero()
        }

        @org.junit.jupiter.api.Test fun `차단이 커밋 전이면 작성자 탈퇴가 기다렸다가 새 차단 행까지 지운다`() {
            val (blocked, withdrawn) = overlap(
                { blockService.block(story.publicId.toString(), blocker.id) },
                { withdrawals.withdraw(owner.id) },
            )
            blocked.getOrThrow()
            withdrawn.getOrThrow()
            assertThat(rows()).isZero()
        }
    }

    /** 신고 처리의 실제 PostgreSQL 동작(MODERATION 5-5-15 저장소 제약, 동시 처리, 시각 정밀도, KNK-2503). */
    @org.junit.jupiter.api.Nested
    inner class ReportResolutions {
        @Autowired lateinit var resolutions: StoryReportResolutionService
        private val base = java.time.Instant.parse("2026-12-17T01:00:00.123456Z")

        @BeforeEach fun publish() {
            story.visibility = StoryVisibility.PUBLIC
            story.status = com.knk.manyak.story.dto.StoryStatus.PUBLISHED
            stories.save(story)
        }

        private fun report(at: java.time.Instant): Long {
            val reporter = users.save(User(nickname = "신고자${UUID.randomUUID().toString().take(8)}"))
            jdbc.update("INSERT INTO story_reports(user_id, story_id, reason, created_at) VALUES (?, ?, 'ETC', ?)",
                reporter.id, story.id, java.sql.Timestamp.from(at))
            return jdbc.queryForObject("SELECT max(id) FROM story_reports", Long::class.java)!!
        }
        private fun request(resolution: com.knk.manyak.story.dto.StoryReportResolution, until: java.time.Instant) = StoryReportResolveRequest(
            resolution, until, if (resolution == com.knk.manyak.story.dto.StoryReportResolution.TAKEN_DOWN) StoryTakedownReason.HATE_SPEECH else null,
            null, "동시 처리 검증")
        /** 감사 기록은 요청 ID를 요구한다. 서비스를 직접 부를 때 요청 필터 대신 넣는다. */
        private fun <T> requested(block: () -> T): T = try {
            org.slf4j.MDC.put("request_id", "postgres-report-resolve")
            block()
        } finally { org.slf4j.MDC.clear() }

        @org.junit.jupiter.api.Test fun `처리 컬럼은 함께 채워야 하고 허용 밖 결과는 체크 제약 위반이다`() {
            val id = report(base)
            assertThatThrownBy { jdbc.update("UPDATE story_reports SET resolved_at = now() WHERE id = ?", id) }
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException::class.java).hasMessageContaining("chk_story_reports_resolution")
            assertThatThrownBy { jdbc.update("UPDATE story_reports SET resolved_at = now(), resolution = 'DELETED', resolved_by_user_id = ? WHERE id = ?", admin.id, id) }
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException::class.java).hasMessageContaining("chk_story_reports_resolution")
            assertThat(jdbc.update("UPDATE story_reports SET resolved_at = now(), resolution = 'NO_VIOLATION', resolved_by_user_id = ? WHERE id = ?", admin.id, id)).isEqualTo(1)
        }

        @org.junit.jupiter.api.Test fun `목록의 마이크로초 시각으로 처리하면 그 시각의 신고까지 닫힌다`() {
            report(base)
            report(base.plusSeconds(1).plusNanos(654_321_000))
            val latest = resolutions.open(AdminReportListRequest()).items.single().latestReportedAt
            assertThat(latest).isEqualTo(base.plusSeconds(1).plusNanos(654_321_000))
            val result = requested { resolutions.resolve(admin.id, story.publicId,
                request(com.knk.manyak.story.dto.StoryReportResolution.NO_VIOLATION, java.time.Instant.parse(latest.toString()))) }
            assertThat(result.resolvedCount).isEqualTo(2)
            assertThat(result.remainingOpenCount).isZero()
        }

        @org.junit.jupiter.api.Test fun `같은 스토리의 동시 처리는 스토리 행 잠금으로 직렬화되고 먼저 커밋한 결과만 남는다`() {
            report(base)
            report(base.plusSeconds(1))
            val firstDone = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val first = pool.submit<StoryReportResolveResponse> {
                    requested { TransactionTemplate(manager).execute {
                        jdbc.execute("SET LOCAL lock_timeout = '5s'")
                        resolutions.resolve(admin.id, story.publicId, request(com.knk.manyak.story.dto.StoryReportResolution.NO_VIOLATION, base.plusSeconds(1)))
                            .also { firstDone.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
                    } }
                }
                if (!firstDone.await(10, TimeUnit.SECONDS)) first.get(1, TimeUnit.SECONDS)
                val second = pool.submit<StoryReportResolveResponse> {
                    requested { resolutions.resolve(admin.id, story.publicId, request(com.knk.manyak.story.dto.StoryReportResolution.TAKEN_DOWN, base.plusSeconds(1))) }
                }
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted {
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'", Long::class.java)).isEqualTo(1)
                }
                release.countDown()
                assertThat(first.get(15, TimeUnit.SECONDS).resolvedCount).isEqualTo(2)
                val late = second.get(15, TimeUnit.SECONDS)
                assertThat(late.resolvedCount).isZero()
                assertThat(late.takenDown).isTrue()
            } finally { release.countDown(); pool.shutdownNow() }
            assertThat(jdbc.queryForList("SELECT DISTINCT resolution FROM story_reports", String::class.java)).containsExactly("NO_VIOLATION")
            assertThat(jdbc.queryForList("SELECT action FROM admin_audit_logs ORDER BY id", String::class.java))
                .containsExactly("STORY_REPORTS_RESOLVED", "STORY_TAKEN_DOWN")
        }
    }

}

/** 실제 PostgreSQL 서비스 통합 검증에서 공유할 수 있는 격리 datasource 설정. */
@TestConfiguration(proxyBeanMethods = false)
class StoryTakedownPostgresConfig {
    @Bean
    fun dataSource(): DataSource = SharedPostgres.database(SharedPostgres.POSTGRES_17, migrated = true)
    @Bean fun recordedEvents() = StoryTakedownPostgresTests.RecordedEvents()
}
