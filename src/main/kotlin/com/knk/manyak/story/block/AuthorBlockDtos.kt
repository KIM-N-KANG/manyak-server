package com.knk.manyak.story.block

import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant

/** 차단 항목(MODERATION 4-2-11, 4-2-13). 작성자의 회원 식별자는 싣지 않는다. */
data class AuthorBlockResponse(
    @field:Schema(description = "차단 공개 식별자. 해제 경로에 씀")
    val blockId: String,
    @field:Schema(description = "작성자의 현재 닉네임")
    val nickname: String,
    @field:Schema(description = "작성자의 현재 프로필 이미지 URL. 없으면 null", nullable = true)
    val profileImageUrl: String?,
    @field:Schema(description = "처음 차단한 시각(UTC). 재요청해도 바뀌지 않음")
    val blockedAt: Instant,
)

data class AuthorBlockListResponse(
    @field:Schema(description = "차단 항목. 차단 시각 내림차순, 같으면 blockId 내림차순. 없으면 빈 배열")
    val items: List<AuthorBlockResponse>,
    @field:Schema(description = "다음 페이지 커서. 마지막 페이지면 null", nullable = true)
    val nextCursor: String?,
)
