package com.knk.manyak.story.controller

import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.story.dto.PublishReviewStatus
import com.knk.manyak.story.dto.StoryStatus
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.repository.StoryReportRepository
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient

/**
 * 소유자 없는(게스트) 스토리의 읽기 판정(KNK-2502, STORY 5-1-2).
 * 공개 상태(발행, 공개, 공개 검수 표시 없음)가 아닌 게스트 스토리는 식별자를 알아도 누구도 읽지 못한다.
 * 검수에서 반려돼 비공개가 된 스토리와 공개 검수 대기 스토리가 여기에 든다. 게스트 본인은 서버가 식별하지 못하므로
 * 익명 요청도 404이고, 이관으로 소유자가 된 뒤 읽는다. 회원 소유 비공개 스토리의 소유자 읽기는 그대로다.
 */
class GuestPrivateStoryReadGateIntegrationTests : IntegrationTest() {

    @Autowired private lateinit var restTestClient: RestTestClient
    @Autowired private lateinit var storyRepository: StoryRepository
    @Autowired private lateinit var storyReportRepository: StoryReportRepository
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var jwt: JwtTokenProvider
    @Autowired private lateinit var databaseCleaner: DatabaseCleaner

    @BeforeEach
    fun setUp() {
        databaseCleaner.cleanAll()
    }

    private fun member(name: String = "회원") = userRepository.save(User(nickname = name))

    private fun token(user: User) = "Bearer ${jwt.issueAccessToken(user.publicId)}"

    /** 공개가 아닌 게스트 스토리: 반려되어 비공개, 공개 검수 필요 비공개, 공개 검수 대기, 초안. */
    private fun hiddenGuestStories(): List<Story> = listOf(
        Story(title = "반려 비공개", visibility = StoryVisibility.PRIVATE, publishReviewStatus = PublishReviewStatus.REJECTED),
        Story(title = "검수 필요 비공개", visibility = StoryVisibility.PRIVATE, publishReviewStatus = PublishReviewStatus.REQUIRED),
        Story(title = "그냥 비공개", visibility = StoryVisibility.PRIVATE),
        Story(title = "검수 대기 공개", visibility = StoryVisibility.PUBLIC, publishReviewStatus = PublishReviewStatus.PENDING),
        Story(title = "초안", status = StoryStatus.DRAFT, visibility = StoryVisibility.PRIVATE),
    ).map(storyRepository::save)

    @Test
    fun `공개가 아닌 게스트 스토리 상세는 익명과 회원 모두 404다`() {
        val viewer = member()
        for (story in hiddenGuestStories()) {
            restTestClient.get().uri("/api/v1/stories/${story.publicId}")
                .exchange().expectStatus().isNotFound
            restTestClient.get().uri("/api/v1/stories/${story.publicId}")
                .header("Authorization", token(viewer))
                .exchange().expectStatus().isNotFound
        }
    }

    @Test
    fun `공개 게스트 스토리 상세는 익명과 회원 모두 읽는다`() {
        val story = storyRepository.save(Story(title = "게스트 공개"))
        restTestClient.get().uri("/api/v1/stories/${story.publicId}")
            .exchange().expectStatus().isOk
            .expectBody().jsonPath("$.title").isEqualTo("게스트 공개")
        restTestClient.get().uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", token(member()))
            .exchange().expectStatus().isOk
    }

    @Test
    fun `일괄 조회는 공개가 아닌 게스트 스토리를 뺀다`() {
        val visible = storyRepository.save(Story(title = "게스트 공개"))
        val hidden = hiddenGuestStories()

        restTestClient.post().uri("/api/v1/stories/batch").contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("storyIds" to (hidden + visible).map { it.publicId.toString() }))
            .exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.length()").isEqualTo(1)
            .jsonPath("$[0].id").isEqualTo(visible.publicId.toString())
    }

    @Test
    fun `공개가 아닌 게스트 스토리의 좋아요와 신고는 404이고 행을 남기지 않는다`() {
        val viewer = member()
        for (story in hiddenGuestStories()) {
            restTestClient.post().uri("/api/v1/stories/${story.publicId}/like")
                .header("Authorization", token(viewer))
                .exchange().expectStatus().isNotFound
            restTestClient.post().uri("/api/v1/stories/${story.publicId}/reports")
                .header("Authorization", token(viewer))
                .contentType(MediaType.APPLICATION_JSON)
                .body("""{"reason":"INAPPROPRIATE"}""")
                .exchange().expectStatus().isNotFound
        }
        assertThat(storyReportRepository.count()).isZero()
    }

    @Test
    fun `회원 소유 비공개 스토리는 소유자만 읽고 타인과 익명은 404다`() {
        val owner = member("소유자")
        val story = storyRepository.save(
            Story(userId = owner.id, title = "회원 반려", visibility = StoryVisibility.PRIVATE, publishReviewStatus = PublishReviewStatus.REJECTED),
        )
        restTestClient.get().uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", token(owner))
            .exchange().expectStatus().isOk
        restTestClient.get().uri("/api/v1/stories/${story.publicId}")
            .header("Authorization", token(member("타인")))
            .exchange().expectStatus().isNotFound
        restTestClient.get().uri("/api/v1/stories/${story.publicId}")
            .exchange().expectStatus().isNotFound
    }
}
