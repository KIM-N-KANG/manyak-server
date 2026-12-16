package com.knk.manyak.global.security

import com.knk.manyak.auth.config.AuthProperties
import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.chat.entity.StoryChat
import com.knk.manyak.chat.repository.StoryChatRepository
import com.knk.manyak.chat.repository.StoryMessageRepository
import com.knk.manyak.credit.dto.CreditReason
import com.knk.manyak.credit.repository.CreditTransactionRepository
import com.knk.manyak.credit.service.CreditWalletService
import com.knk.manyak.credit.service.GuestTrialLimitService
import com.knk.manyak.credit.service.GuestTrialLimitService.Counter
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
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.SoftAssertions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.EntityExchangeResult
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * 인증 수준 `게스트 허용`(CHAT 4-2-1, STORY 4-2-1, KNK-2462).
 *
 * 이어쓰기, 재생성, 입력 수정, 선택지 생성, 간편 제작 스토리라인 생성, 간편 제작 완성의 여섯 경로에서
 * 토큰이 없으면 게스트, 유효한 앱 토큰이면 회원으로 처리하고, 만료와 위조 토큰, 관리자 토큰은 401로 거절한다.
 * 401은 스트림을 열기 전이고 체험과 이프를 소모하지 않으며 AI를 부르지 않는다(CHAT 5-5, STORY 5-5).
 */
class GuestAllowedAuthIntegrationTests : IntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var tokens: JwtTokenProvider
    @Autowired private lateinit var authProperties: AuthProperties
    @Autowired private lateinit var stories: StoryRepository
    @Autowired private lateinit var chats: StoryChatRepository
    @Autowired private lateinit var messages: StoryMessageRepository
    @Autowired private lateinit var wallet: CreditWalletService
    @Autowired private lateinit var transactions: CreditTransactionRepository
    @Autowired private lateinit var trials: GuestTrialLimitService
    @Autowired private lateinit var tags: StoryCreationTagRepository
    @Autowired private lateinit var sessions: StoryCreationSessionRepository
    @Autowired private lateinit var storylines: StoryCreationStorylineRepository

    private val mapper = ObjectMapper()

    @BeforeEach fun clean() = cleaner.cleanAll()

    @Test
    fun `여섯 게스트 허용 경로는 만료 위조 관리자 토큰과 Bearer가 아닌 헤더를 공통 본문의 401로 거절한다`() {
        val member = users.save(User(nickname = "토큰 주인"))
        val invalid = listOf(
            "만료" to "Bearer ${expiredToken(member)}",
            "위조" to "Bearer forged.access.token",
            "관리자" to "Bearer ${tokens.issueAdminToken(member.publicId)}",
            "Bearer 아님" to "Basic dXNlcjpwYXNz",
            "빈 Bearer" to "Bearer ",
            "빈 헤더" to "",
        )
        val soft = SoftAssertions()
        for ((path, body) in GUEST_ALLOWED_PATHS) {
            for ((label, authorization) in invalid) {
                val result = post(path, body, authorization)
                soft.assertThat(result.status.value()).describedAs("$label $path").isEqualTo(401)
                soft.assertThat(result.responseHeaders.getFirst(HttpHeaders.WWW_AUTHENTICATE)).describedAs("$label $path").isEqualTo("Bearer")
                soft.assertThat(result.responseHeaders.contentType?.isCompatibleWith(MediaType.APPLICATION_JSON)).describedAs("$label $path").isTrue()
                val json = mapper.readTree(result.responseBody)
                soft.assertThat(json["code"].asText()).describedAs("$label $path").isEqualTo("UNAUTHORIZED")
                soft.assertThat(json["message"].asText()).describedAs("$label $path").isEqualTo("유효하지 않은 인증입니다.")
                soft.assertThat(json["path"].asText()).describedAs("$label $path").isEqualTo(path)
            }
            // 토큰이 없으면 인증 단계에서 거절하지 않는다(채팅이 없어 서비스가 404 등으로 판정).
            val anonymous = post(path, body, authorization = null)
            soft.assertThat(anonymous.status.value()).describedAs("토큰 없음 $path").isNotEqualTo(401)
            // 유효한 회원 토큰도 인증 단계에서 거절하지 않는다.
            val valid = post(path, body, "Bearer ${tokens.issueAccessToken(member.publicId)}")
            soft.assertThat(valid.status.value()).describedAs("회원 $path").isNotEqualTo(401)
        }
        soft.assertAll()
    }

    @Test
    fun `이어쓰기의 토큰 없음은 게스트, 만료 위조 관리자 토큰은 401, 유효한 회원 토큰은 회원으로 처리한다`() {
        val story = stories.save(Story(title = "게스트 허용 스토리", genre = "판타지"))
        val member = users.save(User(nickname = "이어쓰기 회원"))
        wallet.reward(member.id, 10_000, CreditReason.SIGNUP_REWARD, "signup:${member.id}")
        val guestChat = chats.save(StoryChat(storyId = story.id))
        val memberChat = chats.save(StoryChat(storyId = story.id, userId = member.id))
        val balance = wallet.balanceOf(member.id)

        for (authorization in listOf(
            "Bearer ${expiredToken(member)}",
            "Bearer forged.access.token",
            "Bearer ${tokens.issueAdminToken(member.publicId)}",
        )) {
            for (chat in listOf(guestChat, memberChat)) {
                val result = streamTurn(chat, authorization)
                assertSecurityRejection(result)
                // 스트림을 열지 않는다.
                assertThat(result.responseHeaders.contentType?.isCompatibleWith(MediaType.TEXT_EVENT_STREAM)).isFalse()
            }
        }
        // 401은 체험, 이프, 턴 어느 것도 바꾸지 않는다.
        assertThat(trials.usage(null, DEVICE_ID, Counter.CHAT_TURN).used).isZero()
        assertThat(trials.usage(member.id, null, Counter.CHAT_TURN).used).isZero()
        assertThat(wallet.balanceOf(member.id)).isEqualTo(balance)
        assertThat(transactions.findAll().none { it.reason == CreditReason.CHAT_TURN }).isTrue()
        assertThat(messages.findAll()).isEmpty()

        // 토큰 없음은 게스트: 게스트 채팅을 이어쓰고 기기 체험을 1 쓴다.
        val guest = streamTurn(guestChat, authorization = null)
        assertThat(guest.status.value()).isEqualTo(200)
        assertThat(guest.responseBody).contains("completed")
        assertThat(trials.usage(null, DEVICE_ID, Counter.CHAT_TURN).used).isEqualTo(1)

        // 유효한 회원 토큰은 회원: 회원 채팅을 이어쓰고 기기 체험은 그대로다.
        val memberTurn = streamTurn(memberChat, "Bearer ${tokens.issueAccessToken(member.publicId)}")
        assertThat(memberTurn.status.value()).isEqualTo(200)
        assertThat(memberTurn.responseBody).contains("completed")
        assertThat(trials.usage(null, DEVICE_ID, Counter.CHAT_TURN).used).isEqualTo(1)
        assertThat(chats.findById(memberChat.id).orElseThrow().currentTurn).isEqualTo(1)
    }

    @Test
    fun `스토리라인 생성과 간편 제작 완성의 만료 토큰과 관리자 토큰은 401이고 체험 이프 생성 결과가 없다`() {
        val member = users.save(User(nickname = "간편 제작 회원"))
        wallet.reward(member.id, 10_000, CreditReason.SIGNUP_REWARD, "signup:${member.id}")
        val balance = wallet.balanceOf(member.id)
        val genre = tags.save(
            StoryCreationTag(
                category = SimpleStoryTagCategory.GENRE,
                name = "판타지",
                tagSource = StoryCreationTagSource.PREDEFINED,
                sortOrder = 1,
            ),
        )
        val session = sessions.save(StoryCreationSession(userId = null, status = StoryCreationSessionStatus.STORYLINES_GENERATED))
        val storyline = storylines.save(StoryCreationStoryline(creationSession = session, storylineText = "예시 스토리라인", storylineOrder = 1))
        val sessionsBefore = sessions.count()

        for (authorization in listOf("Bearer ${expiredToken(member)}", "Bearer ${tokens.issueAdminToken(member.publicId)}")) {
            assertSecurityRejection(post(STORYLINES, storylinesBody(genre.id), authorization))
            assertSecurityRejection(post(SIMPLE, simpleStoryBody(session.id, storyline.id), authorization))
        }

        assertThat(sessions.count()).isEqualTo(sessionsBefore)
        assertThat(stories.findAll()).isEmpty()
        assertThat(trials.usage(null, DEVICE_ID, Counter.STORYLINE_GENERATION).used).isZero()
        assertThat(trials.usage(null, DEVICE_ID, Counter.STORY_CREATION).used).isZero()
        assertThat(trials.usage(member.id, null, Counter.STORY_CREATION).used).isZero()
        assertThat(wallet.balanceOf(member.id)).isEqualTo(balance)

        // 토큰 없음은 게스트로 처리해 기기 체험을 쓴다.
        assertThat(post(STORYLINES, storylinesBody(genre.id), authorization = null).status.value()).isEqualTo(201)
        assertThat(trials.usage(null, DEVICE_ID, Counter.STORYLINE_GENERATION).used).isEqualTo(1)
        assertThat(post(SIMPLE, simpleStoryBody(session.id, storyline.id), authorization = null).status.value()).isEqualTo(201)
        assertThat(stories.findAll().single().userId).isNull()
    }

    @Test
    fun `같은 주소에서 게스트 요청 뒤에 온 유효한 회원 토큰 요청은 회원으로 처리된다`() {
        // 요청 제한(KNK-2463)이 읽을 게스트 판정의 전제. 같은 연결 주소에서 와도 회원은 게스트로 판정되지 않는다.
        val member = users.save(User(nickname = "같은 주소 회원"))
        wallet.reward(member.id, 10_000, CreditReason.SIGNUP_REWARD, "signup:${member.id}")
        val genre = tags.save(
            StoryCreationTag(category = SimpleStoryTagCategory.GENRE, name = "판타지", tagSource = StoryCreationTagSource.PREDEFINED, sortOrder = 1),
        )
        repeat(3) { assertThat(post(STORYLINES, storylinesBody(genre.id), authorization = null).status.value()).isEqualTo(201) }

        val memberResult = post(STORYLINES, storylinesBody(genre.id), "Bearer ${tokens.issueAccessToken(member.publicId)}")

        assertThat(memberResult.status.value()).isEqualTo(201)
        assertThat(sessions.findAll().count { it.userId == member.id }).isEqualTo(1)
        // 회원 요청은 기기 체험 카운터를 쓰지 않는다.
        assertThat(trials.usage(null, DEVICE_ID, Counter.STORYLINE_GENERATION).used).isEqualTo(3)
    }

    /**
     * 만료 경계를 경로 사이에서 맞춘다. 앱 토큰 검증기는 시계 오차 60초를 허용하고 리소스 서버(필수 경로)와 선택, 게스트 허용 필터가
     * 같은 JwtDecoder 빈을 쓴다. 그래서 exp 뒤 60초 안의 토큰은 세 수준 모두 회원이고, 60초를 넘은 토큰은 필수와 게스트 허용 경로에서
     * 401, 선택 경로에서 익명이다. 정확한 59, 60, 61초 경계는 시계를 고정한 OptionalJwtAuthenticationFilterTest가 본다.
     * 여기서는 실행 시간에 흔들리지 않게 30초와 90초를 쓴다.
     */
    @Test
    fun `만료 직후 60초 안의 토큰은 모든 인증 수준에서 회원이고 60초를 넘으면 필수와 게스트 허용은 401, 선택은 익명이다`() {
        val member = users.save(User(nickname = "만료 경계 회원"))
        val genre = tags.save(
            StoryCreationTag(category = SimpleStoryTagCategory.GENRE, name = "판타지", tagSource = StoryCreationTagSource.PREDEFINED, sortOrder = 1),
        )
        val withinSkew = "Bearer ${expiredSecondsAgo(member, 30)}"
        val beyondSkew = "Bearer ${expiredSecondsAgo(member, 90)}"

        // 시계 오차 안: 필수 경로 200, 게스트 허용 경로는 회원으로 처리되어 회원 세션이 생기고 기기 체험을 쓰지 않는다.
        assertThat(get("/api/v1/users/me/credits", withinSkew).status.value()).isEqualTo(200)
        assertThat(post(STORYLINES, storylinesBody(genre.id), withinSkew).status.value()).isEqualTo(201)
        assertThat(sessions.findAll().single().userId).isEqualTo(member.id)
        assertThat(trials.usage(null, DEVICE_ID, Counter.STORYLINE_GENERATION).used).isZero()

        // 시계 오차 밖: 필수 401, 게스트 허용 401, 선택 경로는 익명으로 200.
        assertSecurityRejection(get("/api/v1/users/me/credits", beyondSkew))
        assertSecurityRejection(post(STORYLINES, storylinesBody(genre.id), beyondSkew))
        assertThat(get("/api/v1/stories", beyondSkew).status.value()).isEqualTo(200)
        assertThat(sessions.count()).isEqualTo(1)
        assertThat(trials.usage(null, DEVICE_ID, Counter.STORYLINE_GENERATION).used).isZero()
    }

    @Test
    fun `소문자 bearer 접두어도 같은 규칙이다 유효하면 회원 위조면 401`() {
        val member = users.save(User(nickname = "소문자 접두어 회원"))
        val genre = tags.save(
            StoryCreationTag(category = SimpleStoryTagCategory.GENRE, name = "판타지", tagSource = StoryCreationTagSource.PREDEFINED, sortOrder = 1),
        )

        assertSecurityRejection(post(STORYLINES, storylinesBody(genre.id), "bearer forged.access.token"))
        assertThat(post(STORYLINES, storylinesBody(genre.id), "bearer ${tokens.issueAccessToken(member.publicId)}").status.value()).isEqualTo(201)
        assertThat(sessions.findAll().single().userId).isEqualTo(member.id)
        // 필수 경로의 리소스 서버도 소문자 접두어를 같은 토큰으로 받는다.
        assertThat(get("/api/v1/users/me/credits", "bearer ${tokens.issueAccessToken(member.publicId)}").status.value()).isEqualTo(200)
    }

    /** 인증 단계의 거절: 401, `WWW-Authenticate: Bearer`, 공통 오류 본문 `UNAUTHORIZED`(백엔드 1-8 초과 응답 표). */
    private fun assertSecurityRejection(result: EntityExchangeResult<String>) {
        assertThat(result.status.value()).isEqualTo(401)
        assertThat(result.responseHeaders.getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer")
        assertThat(mapper.readTree(result.responseBody)["code"].asText()).isEqualTo("UNAUTHORIZED")
    }

    private fun get(path: String, authorization: String?): EntityExchangeResult<String> =
        client.get().uri(path)
            .apply { if (authorization != null) header(HttpHeaders.AUTHORIZATION, authorization) }
            .exchange().returnResult(String::class.java)

    /** exp가 지금보다 [seconds]초 전인 앱 토큰. */
    private fun expiredSecondsAgo(user: User, seconds: Long): String =
        JwtTokenProvider(authProperties, Clock.fixed(Instant.now().minus(authProperties.accessTtl).minusSeconds(seconds), ZoneOffset.UTC))
            .issueAccessToken(user.publicId)

    private fun streamTurn(chat: StoryChat, authorization: String?): EntityExchangeResult<String> =
        client.post().uri("/api/v1/chats/${chat.publicId}/turns/stream")
            .header("X-Manyak-Device-Id", DEVICE_ID)
            .apply { if (authorization != null) header(HttpHeaders.AUTHORIZATION, authorization) }
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON)
            .body("""{"userInput":"주변을 살핀다."}""")
            .exchange().returnResult(String::class.java)

    private fun post(path: String, body: String, authorization: String?): EntityExchangeResult<String> =
        client.post().uri(path)
            .header("X-Manyak-Device-Id", DEVICE_ID)
            .apply { if (authorization != null) header(HttpHeaders.AUTHORIZATION, authorization) }
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
            .body(body)
            .exchange().returnResult(String::class.java)

    private fun storylinesBody(genreId: Long) = """{"requestId":"${UUID.randomUUID()}","genreTagIds":[$genreId],"protagonist":{}}"""

    private fun simpleStoryBody(sessionId: Long, storylineId: Long) =
        """{"requestId":"${UUID.randomUUID()}","simpleCreationId":$sessionId,"storylineId":$storylineId,"additionalInfos":[]}"""

    /** 서명과 발급자는 맞고 만료 시각이 시계 오차(60초)를 넘겨 지난 앱 토큰. */
    private fun expiredToken(user: User): String =
        JwtTokenProvider(authProperties, Clock.fixed(Instant.now().minus(Duration.ofDays(1)), ZoneOffset.UTC))
            .issueAccessToken(user.publicId)

    private companion object {
        const val DEVICE_ID = "guest-allowed-device"
        const val STORYLINES = "/api/v1/stories/simple/storylines"
        const val SIMPLE = "/api/v1/stories/simple"
        val CHAT_ID: String = UUID.randomUUID().toString()

        /** 스펙 4-2-1의 게스트 허용 경로 전체와 인증 단계를 지나는 데 충분한 본문. */
        val GUEST_ALLOWED_PATHS = listOf(
            "/api/v1/chats/$CHAT_ID/turns/stream" to """{"userInput":"입력"}""",
            "/api/v1/chats/$CHAT_ID/turns/regenerate/stream" to """{"turnId":1}""",
            "/api/v1/chats/$CHAT_ID/turns/edit/stream" to """{"turnId":1,"userInput":"입력"}""",
            "/api/v1/chats/$CHAT_ID/turns/1/choices" to "{}",
            STORYLINES to """{"requestId":"${UUID.randomUUID()}","genreTagIds":[1],"protagonist":{}}""",
            SIMPLE to """{"requestId":"${UUID.randomUUID()}","simpleCreationId":1,"storylineId":1,"additionalInfos":[]}""",
        )
    }
}
