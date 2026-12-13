package com.knk.manyak.global.security

import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.credit.service.GuestTrialLimitService
import com.knk.manyak.credit.service.GuestTrialLimitService.Counter
import com.knk.manyak.story.dto.SimpleStoryTagCategory
import com.knk.manyak.story.dto.StoryCreationTagSource
import com.knk.manyak.story.entity.StoryCreationTag
import com.knk.manyak.story.repository.StoryCreationSessionRepository
import com.knk.manyak.story.repository.StoryCreationTagRepository
import com.knk.manyak.support.AlternateConfigIntegrationTest
import com.knk.manyak.support.DatabaseCleaner
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import java.util.UUID

/**
 * 롤백 스위치 `manyak.request-limit.reject-invalid-token=false`(MANYAK_REQUEST_LIMIT_REJECT_INVALID_TOKEN, 백엔드 설정 3-7)를
 * 설정으로 주입한 컨텍스트에서 게스트 허용 경로가 무효 토큰을 익명(게스트)으로 처리하는지 본다(KNK-2462).
 * 유효한 회원 토큰과 필수 경로의 판정은 스위치와 무관하다.
 */
class GuestAllowedRollbackIntegrationTests : AlternateConfigIntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var tokens: JwtTokenProvider
    @Autowired private lateinit var trials: GuestTrialLimitService
    @Autowired private lateinit var tags: StoryCreationTagRepository
    @Autowired private lateinit var sessions: StoryCreationSessionRepository

    @BeforeEach fun clean() = cleaner.cleanAll()

    @Test
    fun `스위치를 끄면 게스트 허용 경로의 무효 토큰은 게스트로 처리되고 회원 토큰과 필수 경로는 그대로다`() {
        val member = users.save(User(nickname = "롤백 회원"))
        val genre = tags.save(
            StoryCreationTag(category = SimpleStoryTagCategory.GENRE, name = "판타지", tagSource = StoryCreationTagSource.PREDEFINED, sortOrder = 1),
        )

        // 위조 토큰, 관리자 토큰, Bearer가 아닌 값: 401 대신 게스트로 처리해 기기 체험을 쓴다.
        for (authorization in listOf("Bearer forged.access.token", "Bearer ${tokens.issueAdminToken(member.publicId)}", "Basic dXNlcjpwYXNz")) {
            assertThat(postStorylines(genre.id, authorization)).describedAs(authorization.take(12)).isEqualTo(201)
        }
        assertThat(trials.usage(null, DEVICE_ID, Counter.STORYLINE_GENERATION).used).isEqualTo(3)
        assertThat(sessions.findAll().map { it.userId }).containsOnlyNulls()

        // 유효한 회원 토큰은 회원이다.
        assertThat(postStorylines(genre.id, "Bearer ${tokens.issueAccessToken(member.publicId)}")).isEqualTo(201)
        assertThat(sessions.findAll().count { it.userId == member.id }).isEqualTo(1)
        assertThat(trials.usage(null, DEVICE_ID, Counter.STORYLINE_GENERATION).used).isEqualTo(3)

        // 필수 경로의 무효 토큰 401은 스위치와 무관하다.
        val required = client.get().uri("/api/v1/users/me/credits")
            .header(HttpHeaders.AUTHORIZATION, "Bearer forged.access.token")
            .exchange().returnResult(String::class.java)
        assertThat(required.status.value()).isEqualTo(401)
        assertThat(required.responseHeaders.getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer")
    }

    private fun postStorylines(genreId: Long, authorization: String): Int =
        client.post().uri("/api/v1/stories/simple/storylines")
            .header("X-Manyak-Device-Id", DEVICE_ID)
            .header(HttpHeaders.AUTHORIZATION, authorization)
            .contentType(MediaType.APPLICATION_JSON)
            .body("""{"requestId":"${UUID.randomUUID()}","genreTagIds":[$genreId],"protagonist":{}}""")
            .exchange().returnResult(String::class.java).status.value()

    private companion object {
        const val DEVICE_ID = "guest-allowed-rollback-device"
    }
}
