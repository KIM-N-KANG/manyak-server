package com.knk.manyak.story.block

import com.knk.manyak.global.security.CurrentUserId
import com.knk.manyak.global.security.requireUser
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/**
 * 작성자 차단 API(MODERATION 4-2-11~4-2-14, KNK-2476). 인증 필수이고 정지 계정도 처리한다(신고의 정지 403과 분리).
 * 작성자의 회원 식별자는 요청과 응답에 쓰지 않는다.
 */
@Tag(name = "Author Blocks", description = "작성자 차단 API")
@SecurityRequirement(name = "bearerAuth")
@RestController
class AuthorBlockController(private val service: AuthorBlockService) {

    @Operation(
        summary = "작성자 차단",
        description = "스토리의 작성자를 차단합니다. 요청 본문은 없고, 이미 차단한 작성자를 다시 요청해도 같은 항목으로 200입니다. " +
            "정지 계정도 차단할 수 있습니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(responseCode = "200", description = "차단 항목(새로 만들었거나 기존 항목)"),
            ApiResponse(
                responseCode = "400",
                description = "CANNOT_BLOCK_SELF(본인 스토리), AUTHOR_NOT_BLOCKABLE(게스트 소유, 공식 계정, 탈퇴 작성자)",
                content = [Content(schema = Schema(hidden = true))],
            ),
            ApiResponse(responseCode = "401", description = "인증 실패 또는 탈퇴 계정", content = [Content(schema = Schema(hidden = true))]),
            ApiResponse(responseCode = "404", description = "부재, 삭제, 형식 오류, 읽을 수 없는 스토리", content = [Content(schema = Schema(hidden = true))]),
        ],
    )
    @PostMapping("/api/v1/stories/{storyId}/author-block")
    fun blockAuthor(
        @Parameter(description = "차단할 작성자의 스토리 공개 식별자") @PathVariable storyId: String,
        @CurrentUserId userId: Long?,
    ): AuthorBlockResponse = service.block(storyId, requireUser(userId))

    @Operation(
        summary = "스토리 기준 차단 해제",
        description = "스토리의 작성자 차단을 해제합니다. 차단하지 않았거나 차단할 수 없는 작성자여도 204이며 스토리의 공개 범위는 보지 않습니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(responseCode = "204", description = "해제됨(차단이 없던 경우 포함)"),
            ApiResponse(responseCode = "401", description = "인증 실패 또는 탈퇴 계정", content = [Content(schema = Schema(hidden = true))]),
            ApiResponse(responseCode = "404", description = "부재, 삭제, 형식 오류", content = [Content(schema = Schema(hidden = true))]),
        ],
    )
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @DeleteMapping("/api/v1/stories/{storyId}/author-block")
    fun unblockAuthorByStory(
        @Parameter(description = "해제할 작성자의 스토리 공개 식별자") @PathVariable storyId: String,
        @CurrentUserId userId: Long?,
    ) = service.unblockByStory(storyId, requireUser(userId))

    @Operation(summary = "내 차단 목록", description = "차단한 작성자의 닉네임, 프로필 이미지, 차단 시각을 차단 시각 내림차순 커서 페이지로 반환합니다.")
    @ApiResponses(
        value = [
            ApiResponse(responseCode = "200", description = "조회 성공(없으면 빈 배열)"),
            ApiResponse(responseCode = "400", description = "정수가 아닌 limit, 해석할 수 없는 cursor", content = [Content(schema = Schema(hidden = true))]),
            ApiResponse(responseCode = "401", description = "인증 실패 또는 탈퇴 계정", content = [Content(schema = Schema(hidden = true))]),
        ],
    )
    @GetMapping("/api/v1/users/me/blocks")
    fun getMyBlocks(
        @CurrentUserId userId: Long?,
        @Parameter(description = "1~50, 기본 20. 범위 밖은 보정") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "이전 응답의 nextCursor. 첫 페이지는 생략") @RequestParam(required = false) cursor: String?,
    ): AuthorBlockListResponse = service.list(requireUser(userId), limit, cursor)

    @Operation(summary = "차단 해제", description = "내 차단 목록 항목을 해제합니다. 이미 해제했거나 다른 회원의 식별자여도 204입니다.")
    @ApiResponses(
        value = [
            ApiResponse(responseCode = "204", description = "해제됨(없던 경우 포함)"),
            ApiResponse(responseCode = "401", description = "인증 실패 또는 탈퇴 계정", content = [Content(schema = Schema(hidden = true))]),
            ApiResponse(responseCode = "404", description = "UUID가 아닌 blockId", content = [Content(schema = Schema(hidden = true))]),
        ],
    )
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @DeleteMapping("/api/v1/users/me/blocks/{blockId}")
    fun unblockAuthor(
        @Parameter(description = "내 차단 목록 항목의 blockId") @PathVariable blockId: String,
        @CurrentUserId userId: Long?,
    ) = service.unblockById(blockId, requireUser(userId))
}
