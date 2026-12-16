package com.knk.manyak.credit.controller

import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.chat.entity.StoryChat
import com.knk.manyak.chat.repository.StoryChatRepository
import com.knk.manyak.credit.config.GuestTrialProperties
import com.knk.manyak.credit.service.GuestTrialLimitService
import com.knk.manyak.credit.service.GuestTrialLimitService.Counter
import com.knk.manyak.global.error.ApiErrorCodes
import com.knk.manyak.global.error.CodedResponseStatusException
import com.knk.manyak.global.observability.DeviceIdHasher
import com.knk.manyak.global.observability.aicall.AiCallLogRepository
import com.knk.manyak.global.ratelimit.GuestRequestLimitProperties
import com.knk.manyak.global.ratelimit.RequestLimitMode
import com.knk.manyak.story.dto.SimpleStoryTagCategory
import com.knk.manyak.story.dto.StoryCreationSessionStatus
import com.knk.manyak.story.dto.StoryCreationTagSource
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.entity.StoryCreationSession
import com.knk.manyak.story.entity.StoryCreationStoryline
import com.knk.manyak.story.entity.StoryCreationTag
import com.knk.manyak.story.repository.StoryCreationSessionRepository
import com.knk.manyak.story.repository.StoryCreationStorylineRepository
import com.knk.manyak.story.repository.StoryCreationTagRepository
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import java.util.UUID

/**
 * 게스트 체험 닫기 스위치(`manyak.guest-trial.enabled=false`, PAYMENT 4-1-4).
 *
 * 닫혀 있으면 게스트 체험 예약 네 가지가 카운터와 새 기기 상한(A2)을 건드리지 않고 402 `GUEST_TRIAL_LIMIT_EXCEEDED`로 끝나고,
 * 체험 조회의 게스트 응답은 소진 모양이다. 회원 체험과 가입 스냅샷은 그대로다. 스위치는 설정 빈을 바꾸고 되돌린다.
 */
class GuestTrialClosedIntegrationTests : IntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var properties: GuestTrialProperties
    @Autowired private lateinit var limitProperties: GuestRequestLimitProperties
    @Autowired private lateinit var trials: GuestTrialLimitService
    @Autowired private lateinit var redis: StringRedisTemplate
    @Autowired private lateinit var deviceIdHasher: DeviceIdHasher
    @Autowired private lateinit var meterRegistry: MeterRegistry
    @Autowired private lateinit var aiCalls: AiCallLogRepository
    @Autowired private lateinit var tags: StoryCreationTagRepository
    @Autowired private lateinit var sessions: StoryCreationSessionRepository
    @Autowired private lateinit var storylines: StoryCreationStorylineRepository
    @Autowired private lateinit var stories: StoryRepository
    @Autowired private lateinit var chats: StoryChatRepository
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var jwt: JwtTokenProvider
    @Autowired private lateinit var mapper: ObjectMapper

    private var originalA2Mode = RequestLimitMode.OFF
    private var tagId: Long = 0

    @BeforeEach
    fun setUp() {
        cleaner.cleanAll()
        originalA2Mode = limitProperties.a2.mode
        // 새 기기 상한을 막기 단계로 켜 두고, 닫힌 예약이 그 판정을 거치지 않는지 본다.
        limitProperties.a2.mode = RequestLimitMode.BLOCK
        tagId = tags.save(StoryCreationTag(category = SimpleStoryTagCategory.GENRE, name = "판타지", tagSource = StoryCreationTagSource.PREDEFINED)).id
    }

    @AfterEach
    fun restore() {
        properties.enabled = true
        limitProperties.a2.mode = originalA2Mode
        cleaner.cleanAll()
    }

    @Test
    fun `닫혀 있으면 게스트 체험 예약 네 가지가 402로 끝나고 카운터와 새 기기 상한을 건드리지 않는다`() {
        Counter.entries.forEach { counter -> repeat(2) { trials.reserve(USED_DEVICE, counter) } }
        redis.delete(redis.keys("request_limit:A2:*").orEmpty())
        properties.enabled = false
        val before = Counter.entries.associateWith { closed(it) }

        listOf(DEVICE, USED_DEVICE).forEach { device ->
            Counter.entries.forEach { counter ->
                assertThat(trials.reserve(device, counter)).isFalse()
                assertThatThrownBy { trials.reserveForGuestOrNull(null, device, counter) }
                    .isInstanceOfSatisfying(CodedResponseStatusException::class.java) {
                        assertThat(it.statusCode).isEqualTo(HttpStatus.PAYMENT_REQUIRED)
                        assertThat(it.errorCode).isEqualTo(ApiErrorCodes.GUEST_TRIAL_LIMIT_EXCEEDED)
                    }
            }
        }

        assertThat(trialKeys(DEVICE)).isEmpty()
        // 스토리 제작 한도가 1이라 두 번째 예약은 한도에서 멈췄다. 나머지는 2 그대로다.
        Counter.entries.forEach { counter ->
            assertThat(redis.opsForValue().get(deviceKey(USED_DEVICE, counter))).isEqualTo(if (counter == Counter.STORY_CREATION) "1" else "2")
        }
        assertThat(redis.keys("request_limit:A2:*")).isEmpty()
        Counter.entries.forEach { assertThat(closed(it) - before.getValue(it)).isEqualTo(4.0) }
    }

    @Test
    fun `닫혀 있어도 기기 헤더가 없으면 400이 먼저다`() {
        properties.enabled = false

        assertThatThrownBy { trials.reserveForGuestOrNull(null, null, Counter.CHAT_TURN) }
            .isInstanceOfSatisfying(ResponseStatusException::class.java) { assertThat(it.statusCode).isEqualTo(HttpStatus.BAD_REQUEST) }
        client.get().uri("/api/v1/users/me/trials").exchange().expectStatus().isBadRequest
    }

    @Test
    fun `닫혀 있으면 스토리라인 생성은 AI를 부르지 않고 402다`() {
        properties.enabled = false
        val aiCallsBefore = aiCalls.count()

        val response = client.post().uri("/api/v1/stories/simple/storylines")
            .header("X-Manyak-Device-Id", DEVICE)
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("requestId" to UUID.randomUUID(), "genreTagIds" to listOf(tagId), "protagonist" to emptyMap<String, String>()))
            .exchange().expectBody(String::class.java).returnResult()

        assertGuestTrialRejected(response.status.value(), response.responseBody)
        assertThat(aiCalls.count()).isEqualTo(aiCallsBefore)
        assertThat(trialKeys(DEVICE)).isEmpty()
        assertThat(redis.keys("request_limit:A2:*")).isEmpty()
    }

    @Test
    fun `닫혀 있으면 간편 제작은 스토리를 만들지 않고 402다`() {
        val storyline = guestStoryline()
        properties.enabled = false

        val response = client.post().uri("/api/v1/stories/simple")
            .header("X-Manyak-Device-Id", DEVICE)
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"requestId":"${UUID.randomUUID()}","simpleCreationId":${storyline.creationSession.id},"storylineId":${storyline.id},"additionalInfos":[]}""")
            .exchange().expectBody(String::class.java).returnResult()

        assertGuestTrialRejected(response.status.value(), response.responseBody)
        assertThat(stories.findAll()).isEmpty()
        assertThat(trialKeys(DEVICE)).isEmpty()
    }

    @Test
    fun `닫혀 있으면 채팅 턴은 SSE를 열지 않고 402이며 턴이 진행되지 않는다`() {
        val chat = chats.save(StoryChat(storyId = stories.save(Story(title = "닫힘 스토리", genre = "판타지")).id))
        properties.enabled = false

        val response = client.post().uri("/api/v1/chats/${chat.publicId}/turns/stream")
            .header("X-Manyak-Device-Id", DEVICE)
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON)
            .body("""{"userInput":"조용히 주변을 살핀다."}""")
            .exchange().expectBody(String::class.java).returnResult()

        assertGuestTrialRejected(response.status.value(), response.responseBody)
        assertThat(chats.findById(chat.id).orElseThrow().currentTurn).isZero()
        assertThat(trialKeys(DEVICE)).isEmpty()
    }

    @Test
    fun `닫혀 있으면 게스트 체험 조회는 네 카운터 모두 사용량이 한도와 같다`() {
        repeat(2) { trials.reserve(USED_DEVICE, Counter.CHAT_IMAGE) }
        properties.enabled = false

        listOf(DEVICE, USED_DEVICE).forEach { device ->
            client.get().uri("/api/v1/users/me/trials").header("X-Manyak-Device-Id", device)
                .exchange().expectStatus().isOk.expectBody()
                .jsonPath("$.chatTurn.used").isEqualTo(5).jsonPath("$.chatTurn.limit").isEqualTo(5)
                .jsonPath("$.chatImage.used").isEqualTo(5).jsonPath("$.chatImage.limit").isEqualTo(5)
                .jsonPath("$.storyCreation.used").isEqualTo(1).jsonPath("$.storyCreation.limit").isEqualTo(1)
                .jsonPath("$.storylineGeneration.used").isEqualTo(5).jsonPath("$.storylineGeneration.limit").isEqualTo(5)
                .jsonPath("$.chatTurn.remaining").doesNotExist()
        }
        // 조회는 카운터를 바꾸거나 만들지 않는다.
        assertThat(redis.opsForValue().get(deviceKey(USED_DEVICE, Counter.CHAT_IMAGE))).isEqualTo("2")
        assertThat(trialKeys(DEVICE)).isEmpty()
    }

    @Test
    fun `닫혀 있어도 회원 체험 예약, 조회와 가입 스냅샷은 그대로다`() {
        trials.reserve(DEVICE, Counter.CHAT_TURN)
        trials.reserve(DEVICE, Counter.CHAT_TURN)
        properties.enabled = false
        val member = users.save(User(nickname = "닫힘회원"))
        val closedBefore = closedTotal()

        assertThat(trials.snapshotTrialAtSignup(member.id, DEVICE)).isTrue()
        assertThat(trials.reserveMember(member.id, Counter.CHAT_TURN)).isTrue()
        assertThat(trials.reserveMember(member.id, Counter.STORY_CREATION)).isTrue()
        assertThat(trials.reserveForGuestOrNull(member.id, null, Counter.CHAT_TURN)).isNull()
        assertThat(trials.reserveMember(member.id, Counter.CHAT_IMAGE)).isTrue()
        assertThat(trials.restoreMember(member.id, Counter.CHAT_IMAGE)).isTrue()

        client.get().uri("/api/v1/users/me/trials").header("Authorization", "Bearer ${jwt.issueAccessToken(member.publicId)}")
            .exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.chatTurn.used").isEqualTo(3)
            .jsonPath("$.storyCreation.used").isEqualTo(1)
            .jsonPath("$.chatImage.used").isEqualTo(0)
            .jsonPath("$.storylineGeneration.limit").isEmpty
        assertThat(closedTotal()).isEqualTo(closedBefore)
    }

    @Test
    fun `다시 열면 닫기 전 기기 사용량에서 이어진다`() {
        repeat(2) { trials.reserve(USED_DEVICE, Counter.STORYLINE_GENERATION) }
        properties.enabled = false
        assertThat(trials.reserve(USED_DEVICE, Counter.STORYLINE_GENERATION)).isFalse()

        properties.enabled = true

        assertThat(trials.usage(null, USED_DEVICE, Counter.STORYLINE_GENERATION).used).isEqualTo(2)
        assertThat(trials.reserve(USED_DEVICE, Counter.STORYLINE_GENERATION)).isTrue()
        assertThat(redis.opsForValue().get(deviceKey(USED_DEVICE, Counter.STORYLINE_GENERATION))).isEqualTo("3")
    }

    @Test
    fun `열려 있으면 거절 지표가 늘지 않는다`() {
        val before = closedTotal()

        assertThat(trials.reserve(DEVICE, Counter.CHAT_TURN)).isTrue()
        repeat(5) { trials.reserve(DEVICE, Counter.CHAT_TURN) }

        assertThat(closedTotal()).isEqualTo(before)
    }

    private fun assertGuestTrialRejected(status: Int, body: String?) {
        assertThat(status).isEqualTo(402)
        val json = mapper.readTree(body)
        assertThat(json["code"].asText()).isEqualTo("GUEST_TRIAL_LIMIT_EXCEEDED")
    }

    private fun guestStoryline(): StoryCreationStoryline {
        val session = sessions.save(StoryCreationSession(userId = null, status = StoryCreationSessionStatus.STORYLINES_GENERATED))
        return storylines.save(StoryCreationStoryline(creationSession = session, storylineText = "예시 스토리라인", storylineOrder = 1))
    }

    private fun deviceKey(device: String, counter: Counter) = "guest_trial:${deviceIdHasher.hash(device)}:${counter.key}"

    private fun trialKeys(device: String): Set<String> = redis.keys("guest_trial:${deviceIdHasher.hash(device)}:*").orEmpty()

    private fun closed(counter: Counter): Double =
        meterRegistry.find(METRIC).tags("counter", counter.key).counter()?.count() ?: error("기동 때 등록돼 있어야 한다: ${counter.key}")

    private fun closedTotal(): Double = Counter.entries.sumOf { closed(it) }

    private companion object {
        const val DEVICE = "closed-trial-device"
        const val USED_DEVICE = "closed-trial-used-device"
        const val METRIC = "manyak.guest.trial.closed"
    }
}
