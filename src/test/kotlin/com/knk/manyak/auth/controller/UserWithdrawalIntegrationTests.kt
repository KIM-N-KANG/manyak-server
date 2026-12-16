package com.knk.manyak.auth.controller

import com.knk.manyak.auth.entity.SocialAccount
import com.knk.manyak.auth.dto.SocialProvider
import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.SocialAccountRepository
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.auth.token.RefreshTokenStore
import com.knk.manyak.auth.token.RotateResult
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.dto.StoryStatus
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.client.RestTestClient

/**
 * 회원 탈퇴(KNK-1019). soft delete(DELETED) + 개인정보 익명화 + 소셜 연동 tombstone(KNK-1053) + refresh 전체 폐기.
 * 소유 스토리는 공개 상태를 유지한다(2026-08-30 팀 결정 — 작성자 표기는 익명화된 닉네임이 자연 반영).
 */
class UserWithdrawalIntegrationTests : IntegrationTest() {

    private val anonymizedNickname = com.knk.manyak.auth.service.UserWithdrawalService.ANONYMIZED_NICKNAME

    @Autowired private lateinit var restTestClient: RestTestClient
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var socialAccountRepository: SocialAccountRepository
    @Autowired private lateinit var storyRepository: StoryRepository
    @Autowired private lateinit var refreshTokenStore: RefreshTokenStore
    @Autowired private lateinit var jwtTokenProvider: JwtTokenProvider
    @Autowired private lateinit var databaseCleaner: DatabaseCleaner

    @Autowired private lateinit var drafts: com.knk.manyak.story.draft.StoryDraftRepository

    @Test fun `탈퇴는 내 초안을 물리 삭제하고 타인 초안은 유지한다`() {
        val owner = saveMember("탈퇴 작가")
        val other = saveMember("다른 작가")
        fun draft(user: User) = drafts.save(com.knk.manyak.story.draft.StoryDraft(java.util.UUID.randomUUID(), user.id,
            com.knk.manyak.story.draft.StoryDraftMode.GENERAL, com.knk.manyak.story.draft.StoryDraftStage.GENERAL_DRAFT, 1, "{\"text\":\"미등록 입력\"}"))
        val mine = draft(owner); val theirs = draft(other)
        restTestClient.delete().uri("/api/v1/users/me").header("Authorization", "Bearer ${tokenFor(owner)}")
            .exchange().expectStatus().isNoContent
        org.junit.jupiter.api.Assertions.assertFalse(drafts.existsById(mine.id))
        assertTrue(drafts.existsById(theirs.id))
        assertEquals("{\"text\":\"미등록 입력\"}", drafts.findById(theirs.id).orElseThrow().payload)
    }

    @Autowired private lateinit var submissions: com.knk.manyak.story.submission.StorySubmissionRepository
    @Autowired private lateinit var pushTokens: com.knk.manyak.push.repository.DevicePushTokenRepository
    @Autowired private lateinit var notifications: com.knk.manyak.push.inbox.UserNotificationStore
    @Autowired private lateinit var userBlocks: com.knk.manyak.story.block.UserBlockRepository

    @Test fun `탈퇴 정리의 마지막 삭제가 실패하면 앞선 삭제와 계정 변경까지 전부 롤백된다`() {
        // 마지막 단계(알림 내역 삭제)를 실패시켜, 그 앞의 제출본·초안·푸시 토큰 삭제와 flush된 사용자·소셜 변경이
        // 모두 한 트랜잭션으로 되돌아가는지 고정한다. 부분 삭제가 남으면 안 된다.
        val user = saveMember("롤백회원")
        socialAccountRepository.save(SocialAccount(userId = user.id, provider = SocialProvider.GOOGLE, providerUserId = "rollback-sub", email = "rollback@example.com"))
        val submission = submissions.save(com.knk.manyak.story.submission.StorySubmission(userId = user.id,
            kind = com.knk.manyak.story.submission.SubmissionKind.CREATE, payload = "{}"))
        val draft = drafts.save(com.knk.manyak.story.draft.StoryDraft(java.util.UUID.randomUUID(), user.id,
            com.knk.manyak.story.draft.StoryDraftMode.GENERAL, com.knk.manyak.story.draft.StoryDraftStage.GENERAL_DRAFT, 1, "{}"))
        val token = pushTokens.save(com.knk.manyak.push.entity.DevicePushToken(userId = user.id, token = "rollback-token", platform = com.knk.manyak.push.dto.PushPlatform.ANDROID))
        val other = saveMember("차단 상대")
        val madeBlock = userBlocks.save(com.knk.manyak.story.block.UserBlock(blockerUserId = user.id, blockedUserId = other.id, storyId = null))
        val receivedBlock = userBlocks.save(com.knk.manyak.story.block.UserBlock(blockerUserId = other.id, blockedUserId = user.id, storyId = null))
        org.mockito.Mockito.doThrow(org.springframework.dao.TransientDataAccessResourceException("inbox unavailable"))
            .`when`(org.springframework.test.util.AopTestUtils.getUltimateTargetObject<com.knk.manyak.push.inbox.UserNotificationStore>(notifications))
            .deleteForUser(user.id)

        restTestClient.delete().uri("/api/v1/users/me").header("Authorization", "Bearer ${tokenFor(user)}")
            .exchange().expectStatus().is5xxServerError

        val reloaded = userRepository.findById(user.id).orElseThrow()
        assertEquals(UserStatus.ACTIVE, reloaded.status)
        assertEquals("롤백회원", reloaded.nickname)
        assertEquals("rollback@example.com", socialAccountRepository.findByProviderAndProviderUserId(SocialProvider.GOOGLE, "rollback-sub")!!.email)
        assertTrue(submissions.existsById(submission.id))
        assertTrue(drafts.existsById(draft.id))
        assertTrue(pushTokens.existsById(token.id))
        assertTrue(userBlocks.existsById(madeBlock.id))
        assertTrue(userBlocks.existsById(receivedBlock.id))
    }

    @Autowired private lateinit var jdbc: org.springframework.jdbc.core.JdbcTemplate

    @Test fun `탈퇴는 제출본을 지운 뒤에 알림 내역을 지운다`() {
        // NOTIFICATION 4-1-19 "탈퇴와의 순서"가 적어 둔 삭제 순서(제출본 다음 알림 내역)를 고정한다. 검수 완료 알림 기록과
        // 겹칠 때 회원 행 잠금(MODERATION 5-2-1)에 이은 2차 방어다. 리스너 @Order가 뒤집히면 이 테스트가 실패한다.
        val user = saveMember("순서회원")
        submissions.save(com.knk.manyak.story.submission.StorySubmission(userId = user.id,
            kind = com.knk.manyak.story.submission.SubmissionKind.CREATE, payload = "{}"))
        val submissionsLeftAtInboxDeletion = mutableListOf<Long>()
        org.mockito.Mockito.doAnswer { call ->
            // 탈퇴 트랜잭션의 커넥션으로 읽으므로 커밋 전 삭제가 보인다.
            submissionsLeftAtInboxDeletion += jdbc.queryForObject("SELECT count(*) FROM story_submissions WHERE user_id = ?", Long::class.java, user.id)!!
            call.callRealMethod()
        }.`when`(org.springframework.test.util.AopTestUtils.getUltimateTargetObject<com.knk.manyak.push.inbox.UserNotificationStore>(notifications))
            .deleteForUser(user.id)

        restTestClient.delete().uri("/api/v1/users/me").header("Authorization", "Bearer ${tokenFor(user)}")
            .exchange().expectStatus().isNoContent

        assertEquals(listOf(0L), submissionsLeftAtInboxDeletion)
    }

    @Autowired private lateinit var slack: com.knk.manyak.support.SlackCapture

    @BeforeEach
    fun setUp() {
        databaseCleaner.cleanAll()
        slack.reset()
    }

    // ---- 탈퇴 Slack 알림(KNK-2450, ACCOUNT 5-4-7) ----
    // 문구 형식은 WithdrawalSlackNotifierTests가 본다. 여기서는 커밋 경계, 가입 경로 선택, 실패 격리를 본다.

    @Test
    fun `탈퇴가 커밋되면 먼저 연결된 가입 경로와 요청 값으로 한 번 알리고 닉네임은 싣지 않는다`() {
        val user = saveMember("알림회원")
        // 나중에 저장한 연동이 더 먼저 연결됐다. 저장 순서가 아니라 연결 시각으로 고른다.
        socialAccountRepository.save(SocialAccount(userId = user.id, provider = SocialProvider.KAKAO, providerUserId = "alert-kakao", email = null,
            connectedAt = java.time.Instant.now()))
        socialAccountRepository.save(SocialAccount(userId = user.id, provider = SocialProvider.GOOGLE, providerUserId = "alert-google", email = null,
            connectedAt = java.time.Instant.now().minus(Duration.ofDays(3))))

        restTestClient.delete().uri("/api/v1/users/me").header("Authorization", "Bearer ${tokenFor(user)}")
            .header("X-Manyak-Platform", "web").header("X-Manyak-App-Version", "2026.12.1")
            .header("x-vercel-ip-country", "JP").header("Accept-Language", "ko-KR,en;q=0.8")
            .exchange().expectStatus().isNoContent

        val text = slack.await("signup").single()
        assertEquals("*👋 탈퇴 Google*\nWeb, JP, ko, 2026.12.1", text)
        org.assertj.core.api.Assertions.assertThat(text).doesNotContain("알림회원").doesNotContain(anonymizedNickname)
        org.assertj.core.api.Assertions.assertThat(slack.quietly("signup")).hasSize(1)
    }

    @Test
    fun `탈퇴가 롤백되면 탈퇴 알림을 보내지 않는다`() {
        val user = saveMember("롤백알림회원")
        socialAccountRepository.save(SocialAccount(userId = user.id, provider = SocialProvider.GOOGLE, providerUserId = "alert-rollback", email = null))
        org.mockito.Mockito.doThrow(org.springframework.dao.TransientDataAccessResourceException("inbox unavailable"))
            .`when`(org.springframework.test.util.AopTestUtils.getUltimateTargetObject<com.knk.manyak.push.inbox.UserNotificationStore>(notifications))
            .deleteForUser(user.id)

        restTestClient.delete().uri("/api/v1/users/me").header("Authorization", "Bearer ${tokenFor(user)}")
            .exchange().expectStatus().is5xxServerError

        assertEquals(UserStatus.ACTIVE, userRepository.findById(user.id).orElseThrow().status)
        org.assertj.core.api.Assertions.assertThat(slack.quietly("signup")).isEmpty()
    }

    @Test
    fun `Slack 전송이 실패해도 탈퇴는 204로 끝난다`() {
        val user = saveMember()
        socialAccountRepository.save(SocialAccount(userId = user.id, provider = SocialProvider.KAKAO, providerUserId = "alert-fail", email = null))
        slack.failure = IllegalStateException("Slack 연결 실패")

        restTestClient.delete().uri("/api/v1/users/me").header("Authorization", "Bearer ${tokenFor(user)}")
            .exchange().expectStatus().isNoContent

        assertEquals("*👋 탈퇴 Kakao*", slack.await("signup").single())
        assertEquals(UserStatus.DELETED, userRepository.findById(user.id).orElseThrow().status)
    }

    private fun saveMember(nickname: String = "탈퇴예정자"): User =
        userRepository.save(User(nickname = nickname, profileImageUrl = "https://example.com/p.png", status = UserStatus.ACTIVE))

    private fun tokenFor(user: User): String = jwtTokenProvider.issueAccessToken(user.publicId)

    // ---- Apple 토큰 철회(KNK-2363, ACCOUNT 4-1-14, 5-5-7) ----
    // 교환과 철회의 HTTP 동작, 실패 3종, 로그 내용은 AppleTokenRevokerTests가 본다. 여기서는 탈퇴와의 연결만 본다.

    @Autowired private lateinit var appleTokenRevoker: com.knk.manyak.auth.social.AppleTokenRevoker
    @Autowired private lateinit var structuredLogger: com.knk.manyak.global.observability.StructuredLogger

    private fun saveAppleMember(): User = saveMember().also {
        socialAccountRepository.save(SocialAccount(userId = it.id, provider = SocialProvider.APPLE, providerUserId = "apple-sub-${it.id}", email = null))
    }

    private fun withdraw(user: User, body: String?) = restTestClient.method(org.springframework.http.HttpMethod.DELETE).uri("/api/v1/users/me")
        .header("Authorization", "Bearer ${tokenFor(user)}")
        .apply { if (body != null) contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(body) }
        .exchange()

    private fun assertWithdrawn(user: User) =
        assertEquals(UserStatus.DELETED, userRepository.findById(user.id).orElseThrow().status)

    @Test
    fun `Apple 연동 회원이 코드를 보내면 커밋 뒤 그 코드로 철회를 요청한다`() {
        val user = saveAppleMember()
        // 테스트 프로파일은 서명 키가 비어 있어 실제 Apple을 호출하지 않는다. 여기서는 요청 전달만 본다.
        org.mockito.Mockito.doNothing().`when`(appleTokenRevoker).revoke(user.publicId.toString(), "apple-code", "apple-sub-${user.id}")

        withdraw(user, """{"appleAuthorizationCode":"apple-code"}""").expectStatus().isNoContent

        assertWithdrawn(user)
        org.mockito.Mockito.verify(appleTokenRevoker, org.mockito.Mockito.timeout(3000)).revoke(user.publicId.toString(), "apple-code", "apple-sub-${user.id}")
    }

    @Test
    fun `Apple 연동 회원이 코드 없이 탈퇴하면 Apple 호출 없이 WARN을 남기고 204다`() {
        val user = saveAppleMember()

        withdraw(user, null).expectStatus().isNoContent

        assertWithdrawn(user)
        org.mockito.Mockito.verify(structuredLogger, org.mockito.Mockito.timeout(3000)).warn(
            "apple_token_revocation", mapOf("user_public_id" to user.publicId.toString(), "source" to "code", "result" to "code_missing"),
        )
    }

    @Test
    fun `서명 설정이 없으면 Apple 호출 없이 WARN을 남기고 204다`() {
        val user = saveAppleMember()

        withdraw(user, """{"appleAuthorizationCode":"apple-code"}""").expectStatus().isNoContent

        assertWithdrawn(user)
        org.mockito.Mockito.verify(structuredLogger, org.mockito.Mockito.timeout(3000)).warn(
            "apple_token_revocation", mapOf("user_public_id" to user.publicId.toString(), "source" to "code", "result" to "config_missing"),
        )
    }

    @Test
    fun `Apple 연동이 없는 회원의 코드는 무시한다`() {
        val user = saveMember()
        socialAccountRepository.save(SocialAccount(userId = user.id, provider = SocialProvider.GOOGLE, providerUserId = "google-only", email = null))

        withdraw(user, """{"appleAuthorizationCode":"apple-code"}""").expectStatus().isNoContent

        assertWithdrawn(user)
        org.mockito.Mockito.verify(appleTokenRevoker, org.mockito.Mockito.after(300).never())
            .revoke(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any())
    }

    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier(com.knk.manyak.auth.config.AuthConfig.APPLE_REVOCATION_EXECUTOR)
    private lateinit var appleRevocationExecutor: java.util.concurrent.Executor

    @Test
    fun `철회 실행기 대기열이 차면 철회 없이 queue_full WARN을 남기고 탈퇴는 204다`() {
        val user = saveAppleMember()
        org.mockito.Mockito.doThrow(org.springframework.core.task.TaskRejectedException("full"))
            .`when`(appleRevocationExecutor).execute(org.mockito.ArgumentMatchers.any())

        withdraw(user, """{"appleAuthorizationCode":"apple-code"}""").expectStatus().isNoContent

        assertWithdrawn(user)
        org.mockito.Mockito.verify(structuredLogger).warn(
            "apple_token_revocation", mapOf("user_public_id" to user.publicId.toString(), "source" to "code", "result" to "queue_full"),
        )
        org.mockito.Mockito.verify(appleTokenRevoker, org.mockito.Mockito.never())
            .revoke(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any())
    }

    @Test
    fun `Apple 연동 회원의 탈퇴가 구독자 실패로 롤백되면 Apple을 호출하지 않는다`() {
        val user = saveAppleMember()
        org.mockito.Mockito.doThrow(org.springframework.dao.TransientDataAccessResourceException("inbox unavailable"))
            .`when`(org.springframework.test.util.AopTestUtils.getUltimateTargetObject<com.knk.manyak.push.inbox.UserNotificationStore>(notifications))
            .deleteForUser(user.id)

        withdraw(user, """{"appleAuthorizationCode":"apple-code"}""").expectStatus().is5xxServerError

        assertEquals(UserStatus.ACTIVE, userRepository.findById(user.id).orElseThrow().status)
        org.mockito.Mockito.verify(appleTokenRevoker, org.mockito.Mockito.after(300).never())
            .revoke(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any())
        assertTrue(org.mockito.Mockito.mockingDetails(structuredLogger).invocations.none { it.arguments.firstOrNull() == "apple_token_revocation" })
    }

    @Test
    fun `탈퇴 본문 파싱 실패 로그에는 경로 종류 요청 ID만 남고 인가 코드가 없다`() {
        val user = saveMember()
        val logger = org.slf4j.LoggerFactory.getLogger(com.knk.manyak.global.error.GlobalExceptionHandler::class.java) as ch.qos.logback.classic.Logger
        val original = logger.level
        val appender = object : ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>() {
            override fun append(event: ch.qos.logback.classic.spi.ILoggingEvent) {
                event.prepareForDeferredProcessing()
                super.append(event)
            }
        }.apply { start() }
        logger.level = ch.qos.logback.classic.Level.DEBUG
        logger.addAppender(appender)
        try {
            val secret = "AppleSyntheticAuthorizationCode"
            restTestClient.method(org.springframework.http.HttpMethod.DELETE).uri("/api/v1/users/me")
                .header("Authorization", "Bearer ${tokenFor(user)}").header("X-Manyak-Request-Id", "req-withdraw-json")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).body("""{"appleAuthorizationCode":$secret}""")
                .exchange().expectStatus().isBadRequest
            val event = appender.list.single()
            assertEquals(ch.qos.logback.classic.Level.DEBUG, event.level)
            assertEquals(
                "Malformed request body: path=/api/v1/users/me, error_type=HttpMessageNotReadableException, request_id=req-withdraw-json",
                event.formattedMessage,
            )
            assertTrue(event.argumentArray.orEmpty().none { it is Throwable || it.toString().contains(secret) })
            assertNull(event.throwableProxy)
            // 같은 경로의 프로필 수정은 기존처럼 파서 메시지를 남긴다.
            appender.list.clear()
            restTestClient.patch().uri("/api/v1/users/me").header("Authorization", "Bearer ${tokenFor(user)}")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).body("""{"nickname":$secret}""")
                .exchange().expectStatus().isBadRequest
            assertTrue(appender.list.single().formattedMessage.contains("message="))
        } finally {
            logger.detachAppender(appender)
            logger.level = original
            appender.stop()
        }
        assertEquals(UserStatus.ACTIVE, userRepository.findById(user.id).orElseThrow().status)
    }

    // ---- 저장된 토큰 철회(ACCOUNT 4-1-14 "철회할 토큰", 5-5-7) ----

    @Autowired private lateinit var appleTokenCipher: com.knk.manyak.auth.social.AppleTokenCipher

    private fun saveAppleMemberWithToken(stored: String): User = saveMember().also {
        socialAccountRepository.save(SocialAccount(userId = it.id, provider = SocialProvider.APPLE, providerUserId = "apple-sub-${it.id}",
            email = null, appleRefreshToken = stored))
    }

    // ---- 저장과 탈퇴 경쟁(ACCOUNT 5-2 "Apple 갱신 토큰 저장", 5-5-7) ----

    @Autowired private lateinit var appleTokenStorer: com.knk.manyak.auth.social.AppleRefreshTokenStorer
    @Autowired private lateinit var userWithdrawalService: com.knk.manyak.auth.service.UserWithdrawalService
    @Autowired private lateinit var transactionManager: org.springframework.transaction.PlatformTransactionManager

    private fun appleRow(user: User) = socialAccountRepository.findByProviderAndProviderUserId(SocialProvider.APPLE, "apple-sub-${user.id}")!!

    private fun assertExchangeLog(user: User, result: String) = org.mockito.Mockito.verify(structuredLogger, org.mockito.Mockito.timeout(3000))
        .warn("apple_token_exchange", mapOf("user_public_id" to user.publicId.toString(), "result" to result))

    @Test
    fun `탈퇴 커밋 뒤에 온 저장은 0행이라 받은 토큰을 바로 철회하고 unlinked다`() {
        val user = saveAppleMember()
        withdraw(user, null).expectStatus().isNoContent

        appleTokenStorer.storeCiphertext(user.publicId.toString(), "apple-sub-${user.id}", appleTokenCipher.encrypt("late-token"))

        org.mockito.Mockito.verify(appleTokenRevoker).revokeRefreshToken("late-token")
        assertExchangeLog(user, "unlinked")
        assertNull(appleRow(user).appleRefreshToken)
    }

    @Test
    fun `탈퇴가 사용자 행을 잡은 동안 온 저장은 탈퇴 커밋을 기다렸다가 0행이라 바로 철회한다`() {
        val user = saveAppleMember()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            lateinit var future: java.util.concurrent.Future<*>
            org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult {
                // 탈퇴 트랜잭션이 사용자 행만 잡은 상태(Apple 행은 아직 읽지도 쓰지도 않음)에서 저장이 들어온다.
                org.junit.jupiter.api.Assertions.assertNotNull(userRepository.findByIdForUpdate(user.id))
                future = executor.submit {
                    appleTokenStorer.storeCiphertext(user.publicId.toString(), "apple-sub-${user.id}", appleTokenCipher.encrypt("race-token"))
                }
                // 저장이 사용자 행 잠금에서 기다리지 않고 끝나면 직렬화가 빠진 것이다. 그러면 아래 탈퇴가 읽기 전에 저장이 커밋된다.
                org.assertj.core.api.Assertions.assertThatThrownBy { future.get(300, java.util.concurrent.TimeUnit.MILLISECONDS) }
                    .isInstanceOf(java.util.concurrent.TimeoutException::class.java)
                // 이어서 같은 트랜잭션에서 탈퇴를 마친다(바깥 트랜잭션에 합류해 커밋을 여기서 미룬다).
                userWithdrawalService.withdraw(user.id)
            }
            future.get(5, java.util.concurrent.TimeUnit.SECONDS)
        } finally { executor.shutdownNow() }

        org.mockito.Mockito.verify(appleTokenRevoker).revokeRefreshToken("race-token")
        assertExchangeLog(user, "unlinked")
        assertNull(appleRow(user).appleRefreshToken)
        assertWithdrawn(user)
    }

    @Test
    fun `저장이 탈퇴보다 앞서면 탈퇴가 그 토큰을 읽어 철회하고 컬럼을 지운다`() {
        val user = saveAppleMember()
        appleTokenStorer.storeCiphertext(user.publicId.toString(), "apple-sub-${user.id}", appleTokenCipher.encrypt("first-token"))
        org.mockito.Mockito.verify(structuredLogger).event(
            "apple_token_exchange", mapOf("user_public_id" to user.publicId.toString(), "result" to "stored"),
        )
        org.mockito.Mockito.doNothing().`when`(appleTokenRevoker).revoke(user.publicId.toString(), null, "apple-sub-${user.id}", "first-token")

        withdraw(user, null).expectStatus().isNoContent

        org.mockito.Mockito.verify(appleTokenRevoker, org.mockito.Mockito.timeout(3000))
            .revoke(user.publicId.toString(), null, "apple-sub-${user.id}", "first-token")
        assertNull(appleRow(user).appleRefreshToken)
    }

    @Test
    fun `갱신 토큰 저장은 활성 Apple 행에만 되고 탈퇴로 끊긴 행은 0행이다`() {
        val active = saveAppleMember()
        val withdrawn = saveAppleMember()
        withdraw(withdrawn, null).expectStatus().isNoContent

        val now = java.time.Instant.now()
        assertEquals(1, socialAccountRepository.storeAppleRefreshToken(SocialProvider.APPLE, "apple-sub-${active.id}", "v1:a", now))
        assertEquals(0, socialAccountRepository.storeAppleRefreshToken(SocialProvider.APPLE, "apple-sub-${withdrawn.id}", "v1:b", now))
        assertEquals("v1:a", socialAccountRepository.findByProviderAndProviderUserId(SocialProvider.APPLE, "apple-sub-${active.id}")!!.appleRefreshToken)
        assertNull(socialAccountRepository.findByProviderAndProviderUserId(SocialProvider.APPLE, "apple-sub-${withdrawn.id}")!!.appleRefreshToken)
    }

    @Test
    fun `저장된 토큰이 있는 회원의 탈퇴는 그 토큰을 복호화해 철회를 요청하고 컬럼을 지운다`() {
        val user = saveAppleMemberWithToken(appleTokenCipher.encrypt("stored-apple-refresh"))
        org.mockito.Mockito.doNothing().`when`(appleTokenRevoker)
            .revoke(user.publicId.toString(), null, "apple-sub-${user.id}", "stored-apple-refresh")

        withdraw(user, null).expectStatus().isNoContent

        assertWithdrawn(user)
        org.mockito.Mockito.verify(appleTokenRevoker, org.mockito.Mockito.timeout(3000))
            .revoke(user.publicId.toString(), null, "apple-sub-${user.id}", "stored-apple-refresh")
        assertNull(socialAccountRepository.findByProviderAndProviderUserId(SocialProvider.APPLE, "apple-sub-${user.id}")!!.appleRefreshToken)
    }

    @Test
    fun `저장된 토큰을 복호화하지 못하면 요청의 코드로 철회를 요청하고 컬럼을 지운다`() {
        val user = saveAppleMemberWithToken("v1:" + java.util.Base64.getEncoder().encodeToString(ByteArray(40)))
        org.mockito.Mockito.doNothing().`when`(appleTokenRevoker).revoke(user.publicId.toString(), "apple-code", "apple-sub-${user.id}", null)

        withdraw(user, """{"appleAuthorizationCode":"apple-code"}""").expectStatus().isNoContent

        org.mockito.Mockito.verify(appleTokenRevoker, org.mockito.Mockito.timeout(3000))
            .revoke(user.publicId.toString(), "apple-code", "apple-sub-${user.id}", null)
        assertNull(socialAccountRepository.findByProviderAndProviderUserId(SocialProvider.APPLE, "apple-sub-${user.id}")!!.appleRefreshToken)
    }

    @Test
    fun `철회가 실패해도 탈퇴는 204로 완료된다`() {
        val user = saveAppleMember()
        org.mockito.Mockito.doThrow(IllegalStateException("apple down")).`when`(appleTokenRevoker)
            .revoke(user.publicId.toString(), "apple-code", "apple-sub-${user.id}")

        withdraw(user, """{"appleAuthorizationCode":"apple-code"}""").expectStatus().isNoContent

        org.mockito.Mockito.verify(appleTokenRevoker, org.mockito.Mockito.timeout(3000)).revoke(user.publicId.toString(), "apple-code", "apple-sub-${user.id}")
        assertWithdrawn(user)
    }

    @Test
    fun `두 회원이 연속 탈퇴하면 모두 204이고 같은 익명화 닉네임을 갖는다`() {
        val users = listOf(saveMember("첫번째회원"), saveMember("두번째회원"))
        users.forEach { user ->
            restTestClient.delete().uri("/api/v1/users/me")
                .header("Authorization", "Bearer ${tokenFor(user)}")
                .exchange().expectStatus().isNoContent
        }
        users.forEach { user ->
            val withdrawn = userRepository.findById(user.id).orElseThrow()
            assertEquals(UserStatus.DELETED, withdrawn.status)
            assertEquals(com.knk.manyak.auth.service.UserWithdrawalService.ANONYMIZED_NICKNAME, withdrawn.nickname)
        }
    }

    @Test
    fun `탈퇴하면 DELETED 전환과 함께 개인정보가 익명화되고 소셜 연동·refresh가 폐기된다`() {
        val user = saveMember()
        socialAccountRepository.save(
            SocialAccount(
                userId = user.id,
                provider = SocialProvider.GOOGLE,
                providerUserId = "google-sub-1",
                email = "user@example.com",
            ),
        )
        refreshTokenStore.createFamily("refresh-hash-1", user.id, Duration.ofHours(1))

        restTestClient.delete().uri("/api/v1/users/me")
            .header("Authorization", "Bearer ${tokenFor(user)}")
            .exchange()
            .expectStatus().isNoContent

        val reloaded = userRepository.findById(user.id).get()
        assertEquals(UserStatus.DELETED, reloaded.status)
        org.junit.jupiter.api.Assertions.assertNotNull(reloaded.deletedAt)
        assertEquals("탈퇴한 사용자", reloaded.nickname)
        assertNull(reloaded.profileImageUrl)
        assertNull(reloaded.profileThumbnailBase64)
        // 소셜 행은 지우지 않고 tombstone으로 남긴다(KNK-1053 — 재가입이 이 행을 재사용해야 1회성 혜택이 리셋되지 않는다).
        // 개인정보 파기는 email NULL로 충족하고, provider_user_id는 재가입 매칭 키라 남긴다.
        val tombstone = socialAccountRepository.findByProviderAndProviderUserId(SocialProvider.GOOGLE, "google-sub-1")
        org.junit.jupiter.api.Assertions.assertNotNull(tombstone!!.deletedAt)
        assertNull(tombstone.email)
        assertEquals(user.id, tombstone.userId)
        // refresh family 전체 폐기 — 남은 토큰으로 회전하면 Invalid다.
        assertTrue(refreshTokenStore.rotate("refresh-hash-1", "new-hash", "new-raw", Duration.ofHours(1), Duration.ZERO) is RotateResult.Invalid)
    }

    @Test
    fun `탈퇴 후 만료 전 access 토큰의 쓰기 요청은 401이다`() {
        val user = saveMember()
        val story = storyRepository.save(
            Story(title = "탈퇴자 공개 스토리", userId = user.id, visibility = StoryVisibility.PUBLIC, status = StoryStatus.PUBLISHED),
        )
        val token = tokenFor(user)

        restTestClient.delete().uri("/api/v1/users/me")
            .header("Authorization", "Bearer $token")
            .exchange().expectStatus().isNoContent

        // 잔여 access 토큰의 쓰기 경로는 공통 게이트가 401로 막는다(§4-5 B20 확장).
        restTestClient.post().uri("/api/v1/stories/${story.publicId}/like")
            .header("Authorization", "Bearer $token")
            .exchange().expectStatus().isUnauthorized
    }

    @Test
    fun `탈퇴해도 공개 스토리는 유지되고 작성자는 익명화된 닉네임으로 보인다`() {
        val user = saveMember(nickname = "원래닉네임")
        val story = storyRepository.save(
            Story(title = "남는 공개 스토리", userId = user.id, visibility = StoryVisibility.PUBLIC, status = StoryStatus.PUBLISHED),
        )

        restTestClient.delete().uri("/api/v1/users/me")
            .header("Authorization", "Bearer ${tokenFor(user)}")
            .exchange().expectStatus().isNoContent

        // 공개 상태 유지(팀 결정) — 게스트도 계속 읽을 수 있고, author는 익명화된 닉네임이다.
        restTestClient.get().uri("/api/v1/stories/${story.publicId}")
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .jsonPath("$.author.nickname").isEqualTo("탈퇴한 사용자")
            .jsonPath("$.visibility").isEqualTo("PUBLIC")
    }

    @Test
    fun `탈퇴한 계정의 잔여 access 토큰은 전면 401이다(재탈퇴·무가드 쓰기 경로 포함)`() {
        // 탈퇴 후 잔여 토큰은 해석 계층(CurrentUserIdArgumentResolver)에서 전면 무효다(KNK-1019 Codex P1).
        // SuspensionGuard를 거치지 않는 인증 쓰기 경로(출석 크레딧 등)까지 한 번에 닫힌다.
        val user = saveMember()
        val token = tokenFor(user)

        restTestClient.delete().uri("/api/v1/users/me")
            .header("Authorization", "Bearer $token")
            .exchange().expectStatus().isNoContent

        restTestClient.delete().uri("/api/v1/users/me")
            .header("Authorization", "Bearer $token")
            .exchange().expectStatus().isUnauthorized

        restTestClient.post().uri("/api/v1/users/me/credits/attendance")
            .header("Authorization", "Bearer $token")
            .exchange().expectStatus().isUnauthorized

        // 리졸버를 우회해 Jwt를 직접 소비하는 auth/me도 같은 계약이다(KNK-1019 Codex P1).
        restTestClient.get().uri("/api/v1/auth/me")
            .header("Authorization", "Bearer $token")
            .exchange().expectStatus().isUnauthorized

        // @CurrentUserId를 아예 안 쓰는 공개 조회(optional 인증)도 필터가 같은 계약을 집행한다(4차 P2).
        restTestClient.get().uri("/api/v1/stories/00000000-0000-0000-0000-000000000000")
            .header("Authorization", "Bearer $token")
            .exchange().expectStatus().isUnauthorized

        // 이프 수치 조회도 마찬가지다(KNK-1090). BEARER_SKIP에 두면 토큰을 resolve하지 않아 이 경로만 새어나간다.
        restTestClient.get().uri("/api/v1/credits/policies")
            .header("Authorization", "Bearer $token")
            .exchange().expectStatus().isUnauthorized
    }

    @Test
    fun `미인증 탈퇴 요청은 401이다`() {
        restTestClient.delete().uri("/api/v1/users/me")
            .exchange().expectStatus().isUnauthorized
    }
}
