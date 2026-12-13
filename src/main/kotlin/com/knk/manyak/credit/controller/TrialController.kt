package com.knk.manyak.credit.controller

import com.knk.manyak.credit.dto.TrialsResponse
import com.knk.manyak.credit.service.GuestTrialLimitService
import com.knk.manyak.credit.service.GuestTrialLimitService.Counter
import com.knk.manyak.global.security.CurrentUserId
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

@Tag(name = "Credits", description = "이프 API")
@RestController
class TrialController(private val trials: GuestTrialLimitService) {
    @Operation(summary = "체험 사용량·한도 조회", description = "인증 선택. 게스트는 X-Manyak-Device-Id 필수. 회원 스토리라인과 LITE 무료 프로모션 진행 중 회원 chatTurn의 limit은 null(무제한). 게스트 체험이 닫혀 있으면 게스트의 네 항목 모두 used가 limit과 같다(소진).")
    @GetMapping("/api/v1/users/me/trials")
    fun getTrials(
        @CurrentUserId userId: Long?,
        @RequestHeader(name = "X-Manyak-Device-Id", required = false) deviceId: String?,
    ): TrialsResponse = TrialsResponse(
        chatTurn = trials.usage(userId, deviceId, Counter.CHAT_TURN),
        chatImage = trials.usage(userId, deviceId, Counter.CHAT_IMAGE),
        storyCreation = trials.usage(userId, deviceId, Counter.STORY_CREATION),
        storylineGeneration = trials.usage(userId, deviceId, Counter.STORYLINE_GENERATION),
    )
}
