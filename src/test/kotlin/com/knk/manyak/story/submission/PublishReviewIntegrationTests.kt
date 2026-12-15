package com.knk.manyak.story.submission

import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.story.dto.StoryCreationSessionStatus
import com.knk.manyak.story.service.StoryListSort
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.dto.UpdateStoryRequest
import com.knk.manyak.story.dto.PublishReviewGate
import com.knk.manyak.story.dto.PublishReviewStatus
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.entity.StoryCreationSession
import com.knk.manyak.story.entity.StoryCreationStoryline
import com.knk.manyak.story.event.StoryIndexRequestedEvent
import com.knk.manyak.story.home.HomeStorySelector
import com.knk.manyak.story.repository.StoryCreationSessionRepository
import com.knk.manyak.story.repository.StoryCreationStorylineRepository
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.story.repository.StoryPublicSnapshotRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.MockedBoundaryIntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.test.web.servlet.client.RestTestClient
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 간편 제작 공개 검수(KNK-2478, MODERATION 5-5-11, STORY 5-5-10의 공개 검수 행). AI 검수는 결과를 직접 넣어 반영한다. */
@RecordApplicationEvents
@ExtendWith(OutputCaptureExtension::class)
class PublishReviewIntegrationTests : MockedBoundaryIntegrationTest() {
    @Autowired lateinit var client: RestTestClient
    @Autowired lateinit var users: UserRepository
    @Autowired lateinit var tokens: JwtTokenProvider
    @Autowired lateinit var sessions: StoryCreationSessionRepository
    @Autowired lateinit var storylines: StoryCreationStorylineRepository
    @Autowired lateinit var stories: StoryRepository
    @Autowired lateinit var rows: StorySubmissionRepository
    @Autowired lateinit var service: StorySubmissionService
    @Autowired lateinit var transactions: SubmissionTransactions
    @Autowired lateinit var claims: SubmissionClaimStore
    @Autowired lateinit var snapshots: StoryPublicSnapshotRepository
    @Autowired lateinit var home: HomeStorySelector
    @Autowired lateinit var admin: AdminModerationService
    @Autowired lateinit var cleaner: DatabaseCleaner
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var events: ApplicationEvents

    private val lease = Duration.ofSeconds(300)

    @BeforeEach fun clean() { cleaner.cleanAll(); PublishReviewGate.enforced = true }
    @AfterEach fun restore() { PublishReviewGate.enforced = true }

    private fun member(nickname: String = "작가") = users.save(User(nickname = nickname, status = UserStatus.ACTIVE)).also {
        credits.reward(it.id, 100_000, com.knk.manyak.credit.dto.CreditReason.SIGNUP_REWARD, "signup:${it.id}")
    }
    private fun bearer(user: User) = "Bearer ${tokens.issueAccessToken(user.publicId)}"

    private fun complete(owner: User?, visibility: StoryVisibility? = null): Story {
        val session = sessions.save(StoryCreationSession(userId = owner?.id, status = StoryCreationSessionStatus.STORYLINES_GENERATED))
        val storyline = storylines.save(StoryCreationStoryline(creationSession = session, storylineText = "예시 스토리라인", storylineOrder = 1))
        val spec = client.post().uri("/api/v1/stories/simple").header("X-Manyak-Device-Id", "device-publish-review-${UUID.randomUUID()}")
            .contentType(MediaType.APPLICATION_JSON)
        owner?.let { spec.header("Authorization", bearer(it)) }
        val visibilityField = visibility?.let { ""","visibility":"$it"""" } ?: ""
        val body = spec.body("""{"requestId":"${UUID.randomUUID()}","simpleCreationId":${session.id},"storylineId":${storyline.id},"additionalInfos":[]$visibilityField}""")
            .exchange().expectStatus().isCreated.expectBody().returnResult().responseBody!!
        val json = mapper.readTree(body)
        // 완성 응답은 공개 검수 도입 전과 같은 필드만 싣는다.
        assertThat(json.propertyNames().asSequence().toSet()).doesNotContain("publishReviewStatus", "submission", "submissionId")
        return stories.findByPublicIdAndDeletedAtIsNull(UUID.fromString(json.path("id").asText()))!!
    }

    private fun publishRow(story: Story) = rows.findFirstByStoryIdAndKindAndStatusNot(story.id, SubmissionKind.PUBLISH, SubmissionStatus.APPROVED)
    private fun reload(story: Story) = stories.findById(story.id).orElseThrow()
    private fun run(row: StorySubmission, result: ModerationResult) {
        val work = claims.claim(Instant.now(), lease, 10).single { it.id == row.id }
        transactions.finish(row.id, work.attempt, result)
    }
    private fun approve(row: StorySubmission) = run(row, ModerationResult("APPROVED", emptyList(), null))
    private fun reject(row: StorySubmission) = run(row, ModerationResult("REJECTED",
        listOf(ModerationIssue("title", "TEXT", "EXTREME_GORE", "잔혹한 묘사")), null))

    private fun listed(story: Story): Boolean {
        val body = client.get().uri("/api/v1/stories?sort=latest&limit=50").exchange().expectStatus().isOk
            .expectBody().returnResult().responseBody!!
        return String(body).contains(story.publicId.toString())
    }
    private fun detailStatus(story: Story, viewer: User?): Int {
        val spec = client.get().uri("/api/v1/stories/${story.publicId}")
        viewer?.let { spec.header("Authorization", bearer(it)) }
        return spec.exchange().returnResult().status.value()
    }
    private fun exposedEverywhere(story: Story): Boolean {
        val current = reload(story)
        val explore = stories.findExploreCandidates(PublishReviewGate.enforced, null, null).any { it.publicId == story.publicId }
        val homed = home.select(StoryListSort.LATEST, emptyList(), false, null, 50).contains(story.id)
        val flags = listOf(listed(story), explore, homed, current.isPubliclyListed())
        assertThat(flags.distinct()).describedAs("목록, 탐색, 홈, 검색 판정이 같아야 함 %s", flags).hasSize(1)
        return flags.first()
    }

    @Test
    fun `회원의 공개 완성은 PENDING 표시와 대기 행을 남기고 승인 전까지 다른 사람에게 노출되지 않는다`() {
        val owner = member()
        val other = member("독자")
        val story = complete(owner)

        assertThat(story.visibility).isEqualTo(StoryVisibility.PUBLIC)
        assertThat(story.publishReviewStatus).isEqualTo(PublishReviewStatus.PENDING)
        val row = publishRow(story)!!
        assertThat(row.status).isEqualTo(SubmissionStatus.PENDING)
        assertThat(row.userId).isEqualTo(owner.id)
        assertThat(row.payload).isEqualTo("{}")
        assertThat(row.contentHash).hasSize(64)
        assertThat(row.backfill).isFalse()
        assertThat(mapper.readTree(row.inputForm).path("title").asText()).isEqualTo(story.title)
        assertThat(snapshots.findById(story.id)).isEmpty

        assertThat(exposedEverywhere(story)).isFalse()
        assertThat(detailStatus(story, owner)).isEqualTo(200)
        assertThat(detailStatus(story, other)).isEqualTo(404)
        assertThat(detailStatus(story, null)).isEqualTo(404)
        // 소유자의 수정 폼과 내 스토리는 저장값 그대로 공개다.
        assertThat(service.editForm(story.publicId.toString(), owner.id).path("visibility").asText()).isEqualTo("PUBLIC")
        assertThat(service.editForm(story.publicId.toString(), owner.id).path("submission").isNull).isTrue()

        val indexedBefore = events.stream(StoryIndexRequestedEvent::class.java).filter { it.storyId == story.id }.count()
        approve(row)

        val approved = reload(story)
        assertThat(approved.publishReviewStatus).isNull()
        assertThat(approved.title).isEqualTo(story.title)
        assertThat(rows.findById(row.id).orElseThrow().status).isEqualTo(SubmissionStatus.APPROVED)
        assertThat(snapshots.findById(story.id)).isPresent
        assertThat(exposedEverywhere(story)).isTrue()
        assertThat(detailStatus(story, other)).isEqualTo(200)
        val completed = events.stream(StoryModerationCompleted::class.java).toList()
        assertThat(completed).containsExactly(StoryModerationCompleted(owner.id, row.publicId.toString(), story.publicId.toString(),
            SubmissionStatus.APPROVED, row.attempt + 1, story.title))
        // 승인 커밋 뒤 색인 문서를 visible=true로 다시 만든다.
        assertThat(events.stream(StoryIndexRequestedEvent::class.java).filter { it.storyId == story.id }.count()).isEqualTo(indexedBefore + 1)
    }

    @Test
    fun `결정 15 영향대로 검수 대기 중 게스트 소유 스토리는 식별자를 알면 익명으로 읽히고 회원 소유는 남에게 404다`() {
        // MODERATION 결정 15 영향: 게스트 소유 공개 스토리는 식별자를 알면 검수 전에도 읽히는 기존 규칙(Story.isReadableBy)이 남는다.
        // 목록, 탐색, 홈, 검색에서는 둘 다 빠진다.
        val guestStory = complete(null, StoryVisibility.PUBLIC)
        assertThat(guestStory.publishReviewStatus).isEqualTo(PublishReviewStatus.PENDING)
        assertThat(detailStatus(guestStory, null)).isEqualTo(200)
        assertThat(detailStatus(guestStory, member("다른 회원"))).isEqualTo(200)
        assertThat(exposedEverywhere(guestStory)).isFalse()

        val owner = member()
        val memberStory = complete(owner, StoryVisibility.PUBLIC)
        assertThat(memberStory.publishReviewStatus).isEqualTo(PublishReviewStatus.PENDING)
        assertThat(detailStatus(memberStory, null)).isEqualTo(404)
        assertThat(detailStatus(memberStory, member("독자2"))).isEqualTo(404)
        assertThat(detailStatus(memberStory, owner)).isEqualTo(200)
    }

    @Test
    fun `일괄 검수 행의 승인은 아무것도 바꾸지 않고 스냅샷 갱신과 색인 요청과 완료 이벤트를 내지 않는다`() {
        // MODERATION 4-1-15 승인: 아무것도 바꾸지 않고 알리지 않음. 새 완성본의 승인은 첫 시험이 스냅샷과 색인을 본다.
        val owner = member()
        val story = stories.save(Story(userId = owner.id, title = "기존 공개본"))
        val row = rows.save(StorySubmission(userId = owner.id, storyId = story.id, kind = SubmissionKind.PUBLISH, payload = "{}", backfill = true))
        assertThat(snapshots.findById(story.id)).isEmpty

        approve(row)

        val saved = reload(story)
        assertThat(saved.publishReviewStatus).isNull()
        assertThat(saved.visibility).isEqualTo(StoryVisibility.PUBLIC)
        assertThat(rows.findById(row.id).orElseThrow().status).isEqualTo(SubmissionStatus.APPROVED)
        assertThat(snapshots.findById(story.id)).isEmpty
        assertThat(events.stream(StoryIndexRequestedEvent::class.java).filter { it.storyId == story.id }.count()).isZero()
        assertThat(events.stream(StoryModerationCompleted::class.java).count()).isZero()
    }

    @Test
    fun `비공개 완성은 REQUIRED만 남기고 공개 검수 행을 만들지 않는다`() {
        val story = complete(member(), StoryVisibility.PRIVATE)
        assertThat(story.publishReviewStatus).isEqualTo(PublishReviewStatus.REQUIRED)
        assertThat(publishRow(story)).isNull()
    }

    @Test
    fun `게스트 공개 완성은 회원 없는 행을 만들고 반려되면 알림 없이 비공개가 된다`() {
        val story = complete(null)
        val row = publishRow(story)!!
        assertThat(row.userId).isNull()
        assertThat(reload(story).publishReviewStatus).isEqualTo(PublishReviewStatus.PENDING)
        assertThat(exposedEverywhere(story)).isFalse()

        reject(row)

        val rejected = reload(story)
        assertThat(rejected.publishReviewStatus).isEqualTo(PublishReviewStatus.REJECTED)
        assertThat(rejected.visibility).isEqualTo(StoryVisibility.PRIVATE)
        assertThat(rows.findById(row.id).orElseThrow().issues).hasSize(1)
        assertThat(events.stream(StoryModerationCompleted::class.java).count()).isZero()
    }

    @Test
    fun `반려는 비공개 전환과 일반 제작과 같은 완료 이벤트를 남기고 소유자의 상세는 그대로다`() {
        val owner = member()
        val story = complete(owner)
        val row = publishRow(story)!!

        reject(row)

        val rejected = reload(story)
        assertThat(rejected.publishReviewStatus).isEqualTo(PublishReviewStatus.REJECTED)
        assertThat(rejected.visibility).isEqualTo(StoryVisibility.PRIVATE)
        assertThat(rows.findById(row.id).orElseThrow().status).isEqualTo(SubmissionStatus.REJECTED)
        assertThat(detailStatus(story, owner)).isEqualTo(200)
        assertThat(events.stream(StoryModerationCompleted::class.java).toList().single().status).isEqualTo(SubmissionStatus.REJECTED)
        assertThat(exposedEverywhere(story)).isFalse()
    }

    @Test
    fun `영구 이미지 오류는 최종 실패로 반려와 같이 비공개가 되고 일시 실패는 표시를 유지한 채 보류된다`() {
        val owner = member()
        val failed = complete(owner)
        run(publishRow(failed)!!, ModerationResult("REJECTED", emptyList(), "IMAGE_INVALID",
            listOf(ModerationImageError("thumbnailUrl", "IMAGE_INVALID"))))
        assertThat(reload(failed).publishReviewStatus).isEqualTo(PublishReviewStatus.REJECTED)
        assertThat(reload(failed).visibility).isEqualTo(StoryVisibility.PRIVATE)
        assertThat(events.stream(StoryModerationCompleted::class.java).toList().single().status).isEqualTo(SubmissionStatus.FAILED)

        val held = complete(owner)
        val row = publishRow(held)!!
        repeat(3) {
            val due = rows.findById(row.id).orElseThrow().nextAttemptAt ?: Instant.now()
            val work = claims.claim(due, lease, 10).single { it.id == row.id }
            transactions.fail(row.id, work.attempt, "MODEL_CALL_FAILED")
        }
        val saved = rows.findById(row.id).orElseThrow()
        assertThat(saved.heldAt).isNotNull()
        assertThat(saved.status).isEqualTo(SubmissionStatus.PENDING)
        assertThat(reload(held).publishReviewStatus).isEqualTo(PublishReviewStatus.PENDING)
        assertThat(events.stream(SubmissionHeld::class.java).toList().single().kind).isEqualTo(SubmissionKind.PUBLISH)
        assertThat(exposedEverywhere(held)).isFalse()
    }

    @Test
    fun `소유 회원이 탈퇴하면 행은 남아 회원만 비고 정지 회원은 정상 반영된다`() {
        val leaving = member("떠나는 작가")
        val story = complete(leaving)
        val row = publishRow(story)!!
        jdbc.update("UPDATE users SET status = 'DELETED' WHERE id = ?", leaving.id)
        org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult {
            rows.deleteForUser(leaving.id)
            rows.detachPublishReviewsOf(leaving.id)
        }
        assertThat(rows.findById(row.id).orElseThrow().userId).isNull()
        reject(row)
        assertThat(reload(story).visibility).isEqualTo(StoryVisibility.PRIVATE)
        assertThat(events.stream(StoryModerationCompleted::class.java).count()).isZero()

        val suspended = member("정지 작가")
        val other = complete(suspended)
        jdbc.update("UPDATE users SET status = 'SUSPENDED' WHERE id = ?", suspended.id)
        approve(publishRow(other)!!)
        assertThat(reload(other).publishReviewStatus).isNull()
        assertThat(events.stream(StoryModerationCompleted::class.java).toList().single().userId).isEqualTo(suspended.id)
    }

    @Test
    fun `스토리가 삭제되면 행이 지워지고 늦은 결과는 무시된다`() {
        val owner = member()
        val story = complete(owner)
        val row = publishRow(story)!!
        val work = claims.claim(Instant.now(), lease, 10).single { it.id == row.id }
        client.delete().uri("/api/v1/stories/${story.publicId}").header("Authorization", bearer(owner)).exchange().expectStatus().is2xxSuccessful
        transactions.finish(row.id, work.attempt, ModerationResult("APPROVED", emptyList(), null))
        assertThat(rows.findById(row.id)).isEmpty
        assertThat(events.stream(StoryModerationCompleted::class.java).count()).isZero()
    }

    @Test
    fun `회원 API는 공개 검수 행을 드러내지 않는다`() {
        val owner = member()
        val story = complete(owner)
        val row = publishRow(story)!!
        assertThat(service.list(owner.id, 20)).isEmpty()
        for (call in listOf<() -> Any>(
            { service.get(row.publicId.toString(), owner.id) },
            { service.delete(row.publicId.toString(), owner.id) },
            { service.resubmit(row.publicId.toString(), com.knk.manyak.story.dto.CreateGeneralStoryRequest(title = "x", oneLineIntro = "x", genres = emptyList(), storySettings = com.knk.manyak.story.dto.GeneralStorySettingsInput("w", "c", "u", "r"), startSettings = emptyList()), owner.id) },
        )) {
            assertThatThrownBy { call() }.isInstanceOfSatisfying(ResponseStatusException::class.java) { assertThat(it.statusCode.value()).isEqualTo(404) }
        }
        reject(row)
        assertThat(service.list(owner.id, 20)).isEmpty()
        assertThat(service.editForm(story.publicId.toString(), owner.id).path("submission").isNull).isTrue()
    }

    @Test
    fun `REQUIRED에서 공개 단독 수정은 200으로 공개가 되지만 표시가 PENDING이 되어 노출 없이 접수된다`() {
        val owner = member()
        val story = complete(owner, StoryVisibility.PRIVATE)

        val response = service.update(story.publicId.toString(), UpdateStoryRequest(visibility = StoryVisibility.PUBLIC), owner.id)

        assertThat(mapper.valueToTree<tools.jackson.databind.JsonNode>(response).path("visibility").asText()).isEqualTo("PUBLIC")
        val saved = reload(story)
        assertThat(saved.visibility).isEqualTo(StoryVisibility.PUBLIC)
        assertThat(saved.publishReviewStatus).isEqualTo(PublishReviewStatus.PENDING)
        assertThat(publishRow(story)!!.status).isEqualTo(SubmissionStatus.PENDING)
        assertThat(events.stream(PublishReviewRequested::class.java).toList().map { it.trigger })
            .containsExactly(PublishReviewTrigger.VISIBILITY_CHANGE)
        assertThat(exposedEverywhere(story)).isFalse()
        assertThat(snapshots.findById(story.id)).isEmpty
    }

    @Test
    fun `대기 중 공개 범위 변경은 표시와 행을 유지하고 내용 수정은 공개 검수 행을 수정본으로 바꾼다`() {
        val owner = member()
        val story = complete(owner)
        val row = publishRow(story)!!
        service.update(story.publicId.toString(), UpdateStoryRequest(visibility = StoryVisibility.PRIVATE), owner.id)
        service.update(story.publicId.toString(), UpdateStoryRequest(visibility = StoryVisibility.PUBLIC), owner.id)
        assertThat(reload(story).publishReviewStatus).isEqualTo(PublishReviewStatus.PENDING)
        assertThat(publishRow(story)!!.id).isEqualTo(row.id)
        assertThat(exposedEverywhere(story)).isFalse()

        val accepted = service.update(story.publicId.toString(), UpdateStoryRequest(title = "고친 제목"), owner.id)

        assertThat(accepted).isInstanceOf(SubmissionAccepted::class.java)
        assertThat(rows.findById(row.id)).isEmpty
        val update = rows.findAll().single()
        assertThat(update.kind).isEqualTo(SubmissionKind.UPDATE)
        assertThat(reload(story).publishReviewStatus).isEqualTo(PublishReviewStatus.PENDING)
        // 늦게 도착한 공개 검수 결과는 행이 없어 무시된다.
        transactions.finish(row.id, row.attempt + 1, ModerationResult("APPROVED", emptyList(), null))
        assertThat(reload(story).publishReviewStatus).isEqualTo(PublishReviewStatus.PENDING)

        approve(update)
        val approved = reload(story)
        assertThat(approved.publishReviewStatus).isNull()
        assertThat(approved.title).isEqualTo("고친 제목")
        assertThat(exposedEverywhere(story)).isTrue()
    }

    @Test
    fun `PENDING 표시의 수정본 반려는 표시를 REJECTED로 바꾸고 비공개로 둔다`() {
        val owner = member()
        val story = complete(owner)
        service.update(story.publicId.toString(), UpdateStoryRequest(title = "고친 제목"), owner.id)
        reject(rows.findAll().single())
        val saved = reload(story)
        assertThat(saved.publishReviewStatus).isEqualTo(PublishReviewStatus.REJECTED)
        assertThat(saved.visibility).isEqualTo(StoryVisibility.PRIVATE)

        // 수정본 반려에서 나온 REJECTED는 공개 검수 행이 없어 재사용하지 않고 새로 접수한다.
        service.update(story.publicId.toString(), UpdateStoryRequest(visibility = StoryVisibility.PUBLIC), owner.id)
        assertThat(reload(story).publishReviewStatus).isEqualTo(PublishReviewStatus.PENDING)
        assertThat(rows.findAll().map { it.kind }).containsExactly(SubmissionKind.PUBLISH)
        // 끝난 수정본 반려 행은 지워져 미승인 목록에서도 사라진다(MODERATION 5-5-11 수정 반려 뒤 공개 전환).
        assertThat(service.list(owner.id, 20)).isEmpty()
    }

    private fun removedLines(output: CapturedOutput) = output.out.lines().filter { it.contains("moderation_finished_submission_removed") }

    @Test
    fun `끝난 미승인 행을 지우기 전에 식별자와 결과와 사유 분류만 구조화 로그 한 줄로 남긴다`(output: CapturedOutput) {
        val owner = member()
        // 수정본 반려 뒤 공개 전환: 끝난 UPDATE 행
        val edited = complete(owner)
        service.update(edited.publicId.toString(), UpdateStoryRequest(title = "고친 제목"), owner.id)
        val update = rows.findAll().single()
        reject(update)
        service.update(edited.publicId.toString(), UpdateStoryRequest(visibility = StoryVisibility.PUBLIC), owner.id)
        // 공개 검수 실패본 뒤 공개 전환: 끝난 PUBLISH 행
        val failed = complete(owner)
        val failedRow = publishRow(failed)!!
        run(failedRow, ModerationResult("REJECTED", emptyList(), "IMAGE_INVALID", listOf(ModerationImageError("thumbnailUrl", "IMAGE_INVALID"))))
        service.update(failed.publicId.toString(), UpdateStoryRequest(visibility = StoryVisibility.PUBLIC), owner.id)
        // 공개 검수 반려본 뒤 내용 수정: 끝난 PUBLISH 행
        val rejected = complete(owner)
        val rejectedRow = publishRow(rejected)!!
        reject(rejectedRow)
        service.update(rejected.publicId.toString(), UpdateStoryRequest(title = "다시 고친 제목"), owner.id)

        val lines = removedLines(output)
        assertThat(lines).hasSize(3)
        val updateLine = lines.single { it.contains("submission_public_id=${update.publicId}") }
        assertThat(updateLine).contains("story_public_id=${edited.publicId}", "kind=UPDATE", "status=REJECTED", "error_code=null", "issue_rules=EXTREME_GORE")
        assertThat(lines.single { it.contains("submission_public_id=${failedRow.publicId}") })
            .contains("kind=PUBLISH", "status=FAILED", "error_code=IMAGE_INVALID", "issue_rules=-")
        assertThat(lines.single { it.contains("submission_public_id=${rejectedRow.publicId}") })
            .contains("kind=PUBLISH", "status=REJECTED", "issue_rules=EXTREME_GORE")
        // 사용자 입력 원문(반려 사유 문장, 제목)과 회원 식별 정보는 남기지 않는다.
        lines.forEach { line ->
            assertThat(line).doesNotContain("잔혹한 묘사", "고친 제목", owner.publicId.toString(), "user_id")
        }
    }

    @Test
    fun `대기 중인 공개 검수 행을 내용 수정으로 바꿀 때는 끝난 행이 아니라 삭제 로그를 남기지 않는다`(output: CapturedOutput) {
        val owner = member()
        val story = complete(owner)
        service.update(story.publicId.toString(), UpdateStoryRequest(title = "고친 제목"), owner.id)
        assertThat(removedLines(output)).isEmpty()
    }

    private fun publishRows(story: Story) = rows.findAll().filter { it.storyId == story.id && it.kind == SubmissionKind.PUBLISH }

    @Test
    fun `승인된 공개 검수 행은 내용 수정 뒤에도 감사용으로 남고 삭제 로그를 남기지 않는다`(output: CapturedOutput) {
        val owner = member()
        val story = complete(owner)
        val approvedRow = publishRow(story)!!
        approve(approvedRow)
        assertThat(reload(story).publishReviewStatus).isNull()

        val accepted = service.update(story.publicId.toString(), UpdateStoryRequest(title = "고친 제목"), owner.id)

        assertThat(accepted).isInstanceOf(SubmissionAccepted::class.java)
        assertThat(rows.findById(approvedRow.id).orElseThrow().status).isEqualTo(SubmissionStatus.APPROVED)
        assertThat(rows.findAll().filter { it.storyId == story.id }.map { it.kind to it.status })
            .containsExactlyInAnyOrder(SubmissionKind.PUBLISH to SubmissionStatus.APPROVED, SubmissionKind.UPDATE to SubmissionStatus.PENDING)
        assertThat(removedLines(output)).isEmpty()
    }

    @Test
    fun `승인된 공개 검수 행이 있어도 공개 전환은 새 행으로 접수하고 승인 행은 남긴다`(output: CapturedOutput) {
        val owner = member()
        val story = complete(owner)
        val firstApproved = publishRow(story)!!
        approve(firstApproved)
        // 승인 뒤에는 표시가 비어 정상 흐름으로는 다시 REQUIRED나 REJECTED가 되지 않는다. 승인 행과 새 공개 검수 행이
        // 함께 있을 때 접수 경로와 미승인 유일 인덱스를 확인하려고 표시를 직접 둔다.
        stories.save(reload(story).apply { publishReviewStatus = PublishReviewStatus.REJECTED; visibility = StoryVisibility.PRIVATE })

        service.update(story.publicId.toString(), UpdateStoryRequest(visibility = StoryVisibility.PUBLIC), owner.id)

        assertThat(reload(story).publishReviewStatus).isEqualTo(PublishReviewStatus.PENDING)
        val pending = publishRows(story).single { it.status == SubmissionStatus.PENDING }
        assertThat(pending.id).isNotEqualTo(firstApproved.id)
        assertThat(rows.findById(firstApproved.id).orElseThrow().status).isEqualTo(SubmissionStatus.APPROVED)
        assertThat(removedLines(output)).isEmpty()

        approve(pending)
        assertThat(publishRows(story).map { it.status }).containsExactly(SubmissionStatus.APPROVED, SubmissionStatus.APPROVED)
        assertThat(reload(story).publishReviewStatus).isNull()
        assertThat(exposedEverywhere(story)).isTrue()

        // 승인 행이 둘이어도 내용 수정은 막히지 않고 승인 행은 그대로다.
        assertThat(service.update(story.publicId.toString(), UpdateStoryRequest(title = "고친 제목"), owner.id))
            .isInstanceOf(SubmissionAccepted::class.java)
        assertThat(publishRows(story)).hasSize(2)
        assertThat(removedLines(output)).isEmpty()
    }

    @Test
    fun `공개 검수 대기 중에는 표지와 인물 이미지 삭제가 409다`() {
        val owner = member()
        val story = complete(owner)
        assertThat(publishRow(story)!!.status).isEqualTo(SubmissionStatus.PENDING)
        val base = "/api/v1/stories/${story.publicId}"
        client.delete().uri("$base/thumbnail").header("Authorization", bearer(owner)).exchange().expectStatus().isEqualTo(409)
        client.delete().uri("$base/characters/${UUID.randomUUID()}/images/${UUID.randomUUID()}").header("Authorization", bearer(owner))
            .exchange().expectStatus().isEqualTo(409)

        approve(publishRow(story)!!)
        client.delete().uri("$base/thumbnail").header("Authorization", bearer(owner)).exchange().expectStatus().isNoContent
    }

    @Test
    fun `반려 뒤 내용이 같으면 AI 없이 직전 반려를 재사용하고 내용이 바뀌면 다시 검수한다`() {
        val owner = member()
        val story = complete(owner)
        val row = publishRow(story)!!
        reject(row)
        val rejectedAttempt = rows.findById(row.id).orElseThrow().attempt
        val before = events.stream(StoryModerationCompleted::class.java).count()

        val response = service.update(story.publicId.toString(), UpdateStoryRequest(visibility = StoryVisibility.PUBLIC), owner.id)

        assertThat(mapper.valueToTree<tools.jackson.databind.JsonNode>(response).path("visibility").asText()).isEqualTo("PRIVATE")
        val reused = rows.findById(row.id).orElseThrow()
        assertThat(reused.status).isEqualTo(SubmissionStatus.REJECTED)
        assertThat(reused.attempt).isEqualTo(rejectedAttempt + 1)
        assertThat(reused.issues).hasSize(1)
        assertThat(reload(story).publishReviewStatus).isEqualTo(PublishReviewStatus.REJECTED)
        assertThat(reload(story).visibility).isEqualTo(StoryVisibility.PRIVATE)
        val completions = events.stream(StoryModerationCompleted::class.java).toList()
        assertThat(completions).hasSize((before + 1).toInt())
        assertThat(completions.last().status).isEqualTo(SubmissionStatus.REJECTED)
        assertThat(completions.last().attempt).isEqualTo(rejectedAttempt + 1)
        assertThat(events.stream(PublishReviewReused::class.java).count()).isEqualTo(1)
        assertThat(claims.claim(Instant.now(), lease, 10)).isEmpty()

        // 표지 같은 내용이 바뀌면 해시가 달라 새로 접수한다.
        jdbc.update("UPDATE stories SET description = '고친 소개' WHERE id = ?", story.id)
        service.update(story.publicId.toString(), UpdateStoryRequest(visibility = StoryVisibility.PUBLIC), owner.id)
        val fresh = publishRow(story)!!
        assertThat(fresh.id).isNotEqualTo(row.id)
        assertThat(fresh.status).isEqualTo(SubmissionStatus.PENDING)
        assertThat(fresh.contentHash).isNotEqualTo(reused.contentHash)
        assertThat(reload(story).publishReviewStatus).isEqualTo(PublishReviewStatus.PENDING)
    }

    @Test
    fun `공개 검수 실패본은 재사용하지 않고 새로 접수한다`() {
        val owner = member()
        val story = complete(owner)
        val row = publishRow(story)!!
        run(row, ModerationResult("REJECTED", emptyList(), "IMAGE_INVALID", listOf(ModerationImageError("thumbnailUrl", "IMAGE_INVALID"))))
        service.update(story.publicId.toString(), UpdateStoryRequest(visibility = StoryVisibility.PUBLIC), owner.id)
        assertThat(rows.findById(row.id)).isEmpty
        assertThat(publishRow(story)!!.status).isEqualTo(SubmissionStatus.PENDING)
        assertThat(reload(story).visibility).isEqualTo(StoryVisibility.PUBLIC)
    }

    @Test
    fun `일괄 검수 행이 대기 중이면 내용 수정은 409이고 공개 범위 단독 수정은 즉시 반영한다`() {
        val owner = member()
        val story = stories.save(Story(userId = owner.id, title = "기존 공개본"))
        rows.save(StorySubmission(userId = owner.id, storyId = story.id, kind = SubmissionKind.PUBLISH, payload = "{}", backfill = true))

        assertThatThrownBy { service.update(story.publicId.toString(), UpdateStoryRequest(title = "수정"), owner.id) }
            .isInstanceOfSatisfying(ResponseStatusException::class.java) { assertThat(it.statusCode.value()).isEqualTo(409) }
        service.update(story.publicId.toString(), UpdateStoryRequest(visibility = StoryVisibility.PRIVATE), owner.id)
        assertThat(reload(story).visibility).isEqualTo(StoryVisibility.PRIVATE)
        assertThat(reload(story).publishReviewStatus).isNull()
    }

    @Test
    fun `선점은 일괄 검수 행보다 새 접수를 먼저 고른다`() {
        val owner = member()
        val old = (1..3).map { stories.save(Story(userId = owner.id, title = "기존 $it")) }
            .map { rows.save(StorySubmission(userId = owner.id, storyId = it.id, kind = SubmissionKind.PUBLISH, payload = "{}", backfill = true)) }
        val fresh = complete(owner)
        val freshRow = publishRow(fresh)!!
        val claimed = claims.claim(Instant.now(), lease, 2).map { it.id }
        assertThat(claimed).containsExactly(freshRow.id, old.first().id)
    }

    @Test
    fun `공개 검수 설정을 끄면 표시 없이 완성되고 공개 판정이 표시를 무시한다`() {
        val owner = member()
        val other = member("독자")
        val pending = complete(owner)
        val required = complete(owner, StoryVisibility.PRIVATE)
        PublishReviewGate.enforced = false

        val plain = complete(owner)
        assertThat(plain.publishReviewStatus).isNull()
        assertThat(publishRow(plain)).isNull()
        assertThat(exposedEverywhere(plain)).isTrue()
        assertThat(exposedEverywhere(pending)).isTrue()
        assertThat(detailStatus(pending, other)).isEqualTo(200)

        service.update(required.publicId.toString(), UpdateStoryRequest(visibility = StoryVisibility.PUBLIC), owner.id)
        assertThat(reload(required).publishReviewStatus).isNull()
        assertThat(reload(required).visibility).isEqualTo(StoryVisibility.PUBLIC)

        // 이미 대기 중인 행은 실행되어 반려면 비공개가 된다.
        reject(publishRow(pending)!!)
        assertThat(reload(pending).visibility).isEqualTo(StoryVisibility.PRIVATE)
    }

    @Test
    fun `공개 중단은 대기 중인 공개 검수 행을 실패로 끝내고 표시는 그대로 둔다`() {
        val owner = member()
        val adminUser = member("관리자")
        jdbc.update("INSERT INTO admin_accounts(user_id, granted_at) VALUES (?, CURRENT_TIMESTAMP)", adminUser.id)
        val story = complete(owner)
        val row = publishRow(story)!!
        org.slf4j.MDC.put("request_id", "publish-review-takedown")
        try { takedowns.takeDown(adminUser.id, story.publicId, StoryTakedownRequest(com.knk.manyak.story.dto.StoryTakedownReason.ETC, "사유", null)) }
        finally { org.slf4j.MDC.remove("request_id") }
        val failed = rows.findById(row.id).orElseThrow()
        assertThat(failed.status).isEqualTo(SubmissionStatus.FAILED)
        assertThat(failed.errorCode).isEqualTo("STORY_TAKEN_DOWN")
        assertThat(reload(story).publishReviewStatus).isEqualTo(PublishReviewStatus.PENDING)
        assertThat(reload(story).takenDownAt).isNotNull()
    }

    @Test
    fun `관리자 보류 목록은 게스트 행을 owner null로 싣고 제출본 목록과 상세는 회원 소유 행만 싣는다`() {
        jdbc.execute("CREATE ALIAS IF NOT EXISTS jsonb_extract_path_text FOR 'com.knk.manyak.admin.AdminSubmissionJsonFunction.text'")
        val owner = member()
        val memberRow = publishRow(complete(owner))!!
        val guestRow = publishRow(complete(null))!!
        for (row in listOf(memberRow, guestRow)) {
            jdbc.update("UPDATE story_submissions SET held_at = CURRENT_TIMESTAMP, hold_reason = 'MODEL_CALL_FAILED' WHERE id = ?", row.id)
        }
        val holds = admin.holds(AdminHoldListRequest()).items.associateBy { it.submissionId }
        assertThat(holds.keys).containsExactlyInAnyOrder(memberRow.publicId, guestRow.publicId)
        assertThat(holds.getValue(guestRow.publicId).ownerId).isNull()
        assertThat(holds.getValue(guestRow.publicId).kind).isEqualTo(SubmissionKind.PUBLISH)
        assertThat(holds.getValue(memberRow.publicId).ownerId).isEqualTo(owner.publicId)

        val listed = admin.submissions(AdminSubmissionListRequest()).items.map { it.submissionId }
        assertThat(listed).containsExactly(memberRow.publicId)
        assertThat(admin.submission(memberRow.publicId.toString()).summary.kind).isEqualTo(SubmissionKind.PUBLISH)
        assertThatThrownBy { admin.submission(guestRow.publicId.toString()) }
            .isInstanceOfSatisfying(ResponseStatusException::class.java) { assertThat(it.statusCode.value()).isEqualTo(404) }

        val adminUser = member("관리자")
        jdbc.update("INSERT INTO admin_accounts(user_id, granted_at) VALUES (?, CURRENT_TIMESTAMP)", adminUser.id)
        org.slf4j.MDC.put("request_id", "publish-review-release")
        try { admin.release(adminUser.id, guestRow.publicId, "원인 조치") } finally { org.slf4j.MDC.remove("request_id") }
        assertThat(rows.findById(guestRow.id).orElseThrow().heldAt).isNull()
    }

    @Autowired lateinit var takedowns: StoryTakedownService
    @Autowired lateinit var credits: com.knk.manyak.credit.service.CreditWalletService
    @Autowired lateinit var transactionManager: org.springframework.transaction.PlatformTransactionManager
}
