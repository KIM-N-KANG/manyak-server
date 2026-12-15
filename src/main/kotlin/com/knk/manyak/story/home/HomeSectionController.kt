package com.knk.manyak.story.home

import com.knk.manyak.adminkit.security.AdminRequester
import com.knk.manyak.global.security.TokenMemberId
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import java.util.UUID

@Tag(name = "Admin Home Sections", description = "관리자 홈 섹션 API")
@RestController
@RequestMapping("/api/v1/admin/home-sections")
class AdminHomeSectionController(private val sections: HomeSectionService) {
    @GetMapping fun list() = sections.list()
    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    fun create(@RequestBody body: HomeSectionCreateRequest, request: HttpServletRequest) = sections.create(body.raw, AdminRequester.userId(request))
    @PatchMapping("/{sectionId}")
    fun update(@PathVariable sectionId: UUID, @RequestBody body: HomeSectionUpdateRequest, request: HttpServletRequest) = sections.update(sectionId, body.raw, AdminRequester.userId(request))
    @DeleteMapping("/{sectionId}") @ResponseStatus(HttpStatus.NO_CONTENT)
    fun delete(@PathVariable sectionId: UUID, @RequestBody body: HomeSectionDeleteRequest, request: HttpServletRequest) = sections.delete(sectionId, body.raw, AdminRequester.userId(request))
}

@Tag(name = "Stories", description = "스토리 API")
@RestController
class StoryHomeController(private val sections: HomeSectionService) {
    /** 인증이 필요 없는 공개 경로라 토큰을 검사하지 않는다. 유효한 회원 토큰이 있을 때만 그 회원의 차단을 적용한다(STORY 4-1-1). */
    @GetMapping("/api/v1/stories/home") fun home(@TokenMemberId viewerId: Long?) = sections.home(viewerId)
}
