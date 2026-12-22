package com.knk.manyak.chat.controller

import com.knk.manyak.chat.dto.ChatModelResponse
import com.knk.manyak.chat.dto.ChangeChatSettingsRequest
import com.knk.manyak.chat.dto.ChangeChatSettingsResponse
import com.knk.manyak.chat.dto.BatchChatRequest
import com.knk.manyak.chat.dto.ChatChoicesResponse
import com.knk.manyak.chat.dto.ChatDetailResponse
import com.knk.manyak.chat.dto.ChatShareResponse
import com.knk.manyak.chat.dto.ChatSummaryResponse
import com.knk.manyak.chat.dto.ContinueChatRequest
import com.knk.manyak.chat.dto.CreateChatRequest
import com.knk.manyak.chat.dto.CreateChatResponse
import com.knk.manyak.chat.dto.CreateChatShareResponse
import com.knk.manyak.chat.dto.EditChatRequest
import com.knk.manyak.chat.dto.RegenerateChatRequest
import com.knk.manyak.chat.service.ChatQueryService
import com.knk.manyak.chat.service.ChatService
import com.knk.manyak.credit.InsufficientCreditException
import com.knk.manyak.global.error.ApiErrorCodes
import com.knk.manyak.global.error.ApiErrorResponse
import com.knk.manyak.global.error.CodedResponseStatusException
import com.knk.manyak.global.observability.RequestCorrelationFilter
import com.knk.manyak.global.security.CurrentUserId
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.ArraySchema
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletResponse
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

@Tag(name = "Chats", description = "채팅 API")
@Validated
@RestController
@RequestMapping("/api/v1")
class ChatController(
    private val chatService: ChatService,
    private val chatQueryService: ChatQueryService,
) {

    @Operation(summary = "채팅 모델 목록", description = "노출 중인 모델과 정가를 노출 순서로 반환합니다. 회원에게만 진행 중인 promotion을 제공합니다. 회원 턴 체험은 적용 가격이 양수인 LITE에만 적용됩니다. 인증은 선택입니다.")
    @GetMapping("/chats/models")
    fun getModels(@CurrentUserId userId: Long?): List<ChatModelResponse> = chatService.getModels(userId)

    @Operation(summary = "채팅 설정 변경", description = "model과 longResponse 중 보낸 필드만 변경합니다. 하나 이상 필수이며 null은 거절합니다. 진행 중 턴은 시작 시 모델, 가격, 출력 분량을 유지합니다.")
    @PatchMapping("/chats/{chatId}")
    fun changeSettings(
        @PathVariable chatId: String,
        @Valid @RequestBody request: ChangeChatSettingsRequest,
        @CurrentUserId userId: Long?,
    ): ChangeChatSettingsResponse = chatService.changeSettings(chatId, request.model, userId, request.longResponse)

    @Operation(
        summary = "채팅 생성",
        description = "스토리에서 채팅을 시작하고 시작 프롤로그를 반환합니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "201",
                description = "채팅 생성 성공",
                content = [Content(schema = Schema(implementation = CreateChatResponse::class))],
            ),
            ApiResponse(
                responseCode = "400",
                description = "요청 값이 올바르지 않음",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "404",
                description = "스토리를 찾을 수 없음",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
        ],
    )
    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/chats")
    fun createChat(
        @Valid @RequestBody request: CreateChatRequest,
        // optional 인증: 유효 access 토큰이면 로그인 사용자 내부 id, 익명이면 null.
        @CurrentUserId userId: Long?,
    ): CreateChatResponse = chatService.createChat(request, userId)

    @Operation(
        summary = "채팅 ID 목록으로 이전 채팅 목록 조회",
        description = "클라이언트가 로컬스토리지에 보관 중인 chatId 목록으로 이전 채팅 목록을 조회합니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "조회 성공",
                content = [
                    Content(
                        array = ArraySchema(
                            schema = Schema(implementation = ChatSummaryResponse::class),
                            arraySchema = Schema(
                                example = """[{"id":"3f2504e0-4f89-41d3-9a0c-0305e82c3301","storyId":"3f2504e0-4f89-41d3-9a0c-0305e82c3301","storyTitle":"호아킨 아카데미의 무속성 신입생","lastStoryPreview":"검사장은 한순간 숨소리조차 사라진 듯 조용해졌다.","turnCount":2,"updatedAt":"2026-06-12T12:10:00Z"},{"id":"9c5b94b1-35ad-49bb-b118-8e8fc24abf80","storyId":"9c5b94b1-35ad-49bb-b118-8e8fc24abf80","storyTitle":"왕국의 마지막 편지","lastStoryPreview":"봉인이 풀린 편지 끝에서 오래된 왕가의 문장이 희미하게 떠올랐다.","turnCount":1,"updatedAt":"2026-06-12T12:20:00Z"}]""",
                            ),
                        ),
                    ),
                ],
            ),
            ApiResponse(
                responseCode = "400",
                description = "요청 값이 올바르지 않음",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
        ],
    )
    @PostMapping("/chats/batch")
    fun getChatsByIds(
        @Valid @RequestBody request: BatchChatRequest,
        // optional 인증: 열람 불가 항목(회원 요청의 NULL 채팅·타인 소유)을 조용히 제외하는 데 쓴다(스펙 §4-5 B16).
        @CurrentUserId userId: Long?,
    ): List<ChatSummaryResponse> = chatQueryService.getChatsByIds(request, userId)

    @Operation(
        summary = "채팅 상세 조회",
        description = "프롤로그와 지금까지의 사용자 입력, AI 이어쓰기 결과를 조회합니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "조회 성공",
                content = [Content(schema = Schema(implementation = ChatDetailResponse::class))],
            ),
            ApiResponse(
                responseCode = "403",
                description = "채팅 소유자가 아님(회원의 게스트 채팅 조회 포함)",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "404",
                description = "채팅을 찾을 수 없음",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
        ],
    )
    @GetMapping("/chats/{chatId}")
    fun getChatDetail(
        @Parameter(description = "채팅 ID(공개 식별자)")
        @PathVariable chatId: String,
        @CurrentUserId userId: Long?,
    ): ChatDetailResponse = chatQueryService.getChatDetail(chatId, userId)

    @Operation(
        summary = "채팅 공유 발급",
        description = "발급 시점까지의 채팅을 읽기 전용으로 여는 공유 링크를 발급합니다(스펙 §4-3-11). 요청 본문은 없습니다. " +
            "접근 규칙은 채팅 상세 조회와 동일하며(소유 채팅은 소유자만, 소유자 없는 게스트 채팅은 게스트만), " +
            "같은 커트라인으로 다시 호출하면 새로 만들지 않고 기존 공유를 그대로 반환합니다(멱등). " +
            "턴이 진행된 뒤 발급하면 새 커트라인의 공유가 새로 생기며, 기존 공유도 계속 유효합니다. " +
            "발급된 공유는 AI 검수를 통과한 뒤에 열리며, 그 전까지 열람은 404입니다(KNK-2500). 응답 모양은 같습니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "201",
                description = "공유 발급 성공(멱등 재발급 포함)",
                content = [Content(schema = Schema(implementation = CreateChatShareResponse::class))],
            ),
            ApiResponse(
                responseCode = "403",
                description = "채팅 소유자가 아님(회원의 게스트 채팅 공유 포함)",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "404",
                description = "채팅을 찾을 수 없음(이미 삭제됨 포함)",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
        ],
    )
    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/chats/{chatId}/shares")
    fun createChatShare(
        @Parameter(description = "채팅 ID(공개 식별자)")
        @PathVariable chatId: String,
        // optional 인증: 상세 조회와 동일한 소유권 게이트에 쓴다(§4-5).
        @CurrentUserId userId: Long?,
    ): CreateChatShareResponse = chatService.createChatShare(chatId, userId)

    @Operation(
        summary = "공유된 채팅 열람",
        description = "공유 토큰으로 공유된 채팅을 조회합니다(스펙 §4-3-11). **인증이 필요하지 않습니다** — 추측 불가 UUID 링크 " +
            "보유가 접근 수단입니다. 발급 시점 커트라인 이하의 턴만 반환하므로 이후 원본이 진행돼도 내용은 변하지 않으며, " +
            "커트라인 이내 턴이 재생성되면 활성본이 반영됩니다. 스토리 제목은 열람자가 그 스토리를 읽을 수 있을 때만 " +
            "조회 시점의 값이고, 비공개로 전환됐거나 삭제됐으면 채팅 시작 시점의 스냅샷입니다(KNK-1059). 프롤로그도 같은 규칙입니다. " +
            "열람에 불필요한 choices·suggestedInputs와 원본 chatId는 싣지 않습니다. " +
            "AI 검수를 통과한 공유만 열리고, aiOutput에서 실시간 이미지 마커는 빼고 인물 이미지 마커는 둡니다(KNK-2500).",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "조회 성공",
                content = [Content(schema = Schema(implementation = ChatShareResponse::class))],
            ),
            ApiResponse(
                responseCode = "404",
                description = "공유를 찾을 수 없음(형식 오류, 부재, 원본 채팅 삭제, 검수 전이거나 반려, 검수 뒤 내용 변경을 동일 처리)",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
        ],
    )
    @GetMapping("/shares/{shareId}")
    fun getChatShare(
        @Parameter(description = "공유 열람 토큰(공개 식별자)")
        @PathVariable shareId: String,
        // 인증은 필요 없지만, 토큰이 실려 있으면 그 요청자로 스토리 읽기 권한을 판정한다(KNK-1059).
        // 익명 열람은 null이라 공개 스토리만 현재 제목을 본다.
        @CurrentUserId userId: Long?,
    ): ChatShareResponse = chatQueryService.getChatShare(shareId, userId)

    @Operation(
        summary = "채팅 삭제",
        description = "채팅을 소프트 삭제합니다. 삭제된 채팅은 목록·상세 조회에서 제외됩니다. " +
            "인증은 선택이며 회원 소유 채팅은 소유자만(타인·미인증 403), 소유자 없는 게스트 채팅은 허용합니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(responseCode = "204", description = "삭제 성공"),
            ApiResponse(
                responseCode = "403",
                description = "채팅 소유자가 아님",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "404",
                description = "채팅을 찾을 수 없음(이미 삭제됨 포함)",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
        ],
    )
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @DeleteMapping("/chats/{chatId}")
    fun deleteChat(
        @Parameter(description = "채팅 ID(공개 식별자)")
        @PathVariable chatId: String,
        @CurrentUserId userId: Long?,
    ) = chatService.deleteChat(chatId, userId)

    @Operation(
        summary = "채팅 이어쓰기 스트리밍",
        description = "사용자 입력을 바탕으로 앞선 채팅 맥락에 이어지는 이야기를 생성하고 SSE로 스트리밍합니다. 사용자 입력은 캐릭터 프로필 설정, 다음 행동, 대사, 분위기, 감정, 연출 방향 등을 모두 포함할 수 있습니다. 연결이 끊겨도 생성과 저장은 계속됩니다. 생성 마감은 요청 접수부터 큐 대기 포함 120초입니다. started에는 UUID generationId가 포함됩니다. lastTurnId 생략은 비교 생략, 명시적 null은 첫 턴에만 일치합니다. 스트리밍은 started, token, completed 순서로 전달되며 completed 이벤트에는 최종 저장된 aiOutput 전체가 포함됩니다. 실패 시 error 이벤트를 전달할 수 있습니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "SSE 스트리밍 시작 성공",
                content = [
                    Content(
                        mediaType = MediaType.TEXT_EVENT_STREAM_VALUE,
                        schema = Schema(
                            type = "string",
                            example = "event: started\ndata: {\"chatId\":\"3f2504e0-4f89-41d3-9a0c-0305e82c3301\",\"generationId\":\"8cbb9623-bc5e-478b-85a4-614c73f18e75\"}\n\nevent: token\ndata: {\"text\":\"검\"}\n\nevent: token\ndata: {\"text\":\"사\"}\n\nevent: completed\ndata: {\"chatId\":\"3f2504e0-4f89-41d3-9a0c-0305e82c3301\",\"turnId\":3,\"aiOutput\":\"검사장은 한순간 숨소리조차 사라진 듯 조용해졌다.\"}\n\nevent: error\ndata: {\"code\":\"AI_STREAM_FAILED\",\"message\":\"AI 응답 생성 중 오류가 발생했습니다.\"}\n\n",
                        ),
                    ),
                ],
            ),
            ApiResponse(
                responseCode = "400",
                description = "요청 값이 올바르지 않음(게스트의 X-Manyak-Device-Id 헤더 누락 포함)",
                // SSE 엔드포인트(produces=text/event-stream)지만 에러는 동기 application/json 바디로 나가므로 mediaType을 명시한다.
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "401",
                description = "게스트 허용 경로의 만료·위조 토큰과 관리자 토큰(UNAUTHORIZED). 토큰이 없으면 게스트로 처리합니다. SSE를 열기 전 동기 JSON으로 응답합니다.",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "402",
                description = "이프 잔액 부족(회원) 또는 게스트 체험 한도 소진. SSE를 열기 전 동기 JSON으로 응답합니다.",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "403",
                description = "회원 소유 채팅에 소유자가 아닌 요청(토큰 누락·타 회원). 소유자만 이어쓸 수 있습니다.",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "404",
                description = "채팅을 찾을 수 없음",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(responseCode = "409", description = "CHAT_TURN_IN_PROGRESS: 생성 중, CHAT_TURN_STALE: lastTurnId 불일치", content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))]),
            ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE: 생성 상태 Redis 획득 오류. 과금 없음", content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))]),
        ],
    )
    @PostMapping(
        "/chats/{chatId}/turns/stream",
        produces = [MediaType.TEXT_EVENT_STREAM_VALUE],
    )
    fun streamChatTurn(
        @Parameter(description = "채팅 ID(공개 식별자)")
        @PathVariable chatId: String,
        @Valid @RequestBody request: ContinueChatRequest,
        // 게스트 허용 인증: 유효 앱 토큰이면 로그인 사용자 내부 id, 토큰이 없으면 게스트(null). 무효 토큰은 필터가 401로 끝낸다.
        @CurrentUserId userId: Long?,
        // 게스트 체험 한도 판정용(스펙 §4-3-7). 회원 요청은 사용하지 않는다.
        @RequestHeader(value = RequestCorrelationFilter.HEADER_DEVICE_ID, required = false) deviceId: String?,
        response: HttpServletResponse,
    ): SseEmitter {
        // SSE 본문은 UTF-8 한글을 포함한다. SseEmitter는 Content-Type을 charset 없는
        // text/event-stream으로 고정해 produces의 charset이 무시되므로, 여기서 직접
        // charset=UTF-8을 지정한다. 없으면 일부 클라이언트가 text/* 기본값 ISO-8859-1로
        // 디코딩해 한글이 깨진다. (세션 404는 아래 호출에서 동기로 던져지며, 에러 응답은
        // 메시지 컨버터가 application/json으로 Content-Type을 다시 덮어쓴다.)
        response.contentType = "${MediaType.TEXT_EVENT_STREAM_VALUE};charset=UTF-8"
        return try {
            chatService.streamChatTurn(chatId = chatId, request = request, userId = userId, deviceId = deviceId)
        } catch (exception: InsufficientCreditException) {
            // 회원 선차감은 streamChatTurn이 SseEmitter를 만들기 전에 동기로 수행하므로, 잔액 부족 예외는
            // 스트림이 열리기 전에 이 요청 스레드로 전파된다. 여기서 402로 변환해 동기 HTTP 응답으로 돌려준다
            // (스트림 안 error 이벤트가 아님, 스펙 §4-3-7). 공유 @ControllerAdvice를 추가하지 않고 컨트롤러에서 지역 변환한다.
            throw CodedResponseStatusException(
                HttpStatus.PAYMENT_REQUIRED,
                ApiErrorCodes.INSUFFICIENT_CREDIT,
                "이프가 부족합니다.",
                exception,
            )
        }
    }

    @Operation(
        summary = "채팅 생성 스트림 재연결",
        description = "보관 중인 생성 이벤트를 처음부터 재생하고 새 이벤트를 이어서 받습니다. 생성과 과금을 반복하지 않습니다. " +
            "큐 대기 중 스트림이 없어도 생성 중 키가 해당 ID이면 기다립니다. completed 또는 error 수신 시 종료합니다.",
    )
    @ApiResponses(value = [
        ApiResponse(responseCode = "200", description = "처음부터 SSE 재생", content = [Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE)]),
        ApiResponse(responseCode = "403", description = "채팅 상세 조회 권한 없음", content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "404", description = "채팅 없음·삭제·형식 오류 또는 스트림과 해당 생성 중 키 모두 없음", content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))]),
        ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE: 수신 연결 상한 초과 또는 Redis 조회 오류", content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))]),
    ])
    @GetMapping("/chats/{chatId}/generations/{generationId}/stream", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun resumeGeneration(
        @Parameter(description = "채팅 공개 UUID") @PathVariable chatId: String,
        @Parameter(description = "started 또는 generatingTurn에서 받은 생성 UUID") @PathVariable generationId: String,
        @CurrentUserId userId: Long?,
        response: HttpServletResponse,
    ): SseEmitter {
        response.contentType = "${MediaType.TEXT_EVENT_STREAM_VALUE};charset=UTF-8"
        return chatService.resumeGeneration(chatId, generationId, userId)
    }

    @Operation(
        summary = "채팅 선택지 생성",
        description = "마지막 턴의 다음 행동 선택지 3개를 생성해 저장합니다(스펙 §4-3-3, 선택지 분리). 이어쓰기와 달리 동기 JSON이며 " +
            "선택지 생성은 무료입니다(크레딧·게스트 채팅 한도 미소모). 프론트엔드는 응답 본문이 아니라 채팅 상세 재조회의 " +
            "turns[].choices로 렌더하며, turnId가 마지막 턴이 아니면 409, 이미 선택지가 있으면 AI 호출 없이 기존 값을 반환합니다. " +
            "위기 안내 턴(AI completed.turnKind=CRISIS_NOTICE)은 선택지를 만들지 않으므로 AI 호출 없이 200 빈 목록을 반환합니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "선택지 생성·저장 성공(멱등 재호출 포함). 위기 안내 턴은 빈 목록",
                content = [Content(schema = Schema(implementation = ChatChoicesResponse::class))],
            ),
            ApiResponse(
                responseCode = "401",
                description = "게스트 허용 경로의 만료·위조 토큰과 관리자 토큰(UNAUTHORIZED). 토큰이 없으면 게스트로 처리합니다.",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "403",
                description = "회원 소유 채팅에 소유자가 아닌 요청(토큰 누락·타 회원)",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "404",
                description = "채팅을 찾을 수 없거나 선택지를 생성할 턴이 없음(턴 0개)",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "409",
                description = "CHAT_TURN_STALE: turnId가 서버의 마지막 턴이 아니거나 본문이 재생성됨",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "502",
                description = "AI 선택지 생성 요청 실패(프론트 재시도 대상)",
                content = [Content(schema = Schema(implementation = ApiErrorResponse::class))],
            ),
        ],
    )
    @PostMapping("/chats/{chatId}/turns/{turnId}/choices")
    fun generateChoices(
        @Parameter(description = "채팅 ID(공개 식별자)")
        @PathVariable chatId: String,
        @Parameter(description = "턴 ID(마지막 턴의 ASSISTANT 메시지 ID)")
        @PathVariable turnId: Long,
        // 게스트 허용 인증: 유효 앱 토큰이면 로그인 사용자 내부 id, 토큰이 없으면 게스트(null). 무효 토큰은 필터가 401로 끝낸다.
        @CurrentUserId userId: Long?,
    ): ChatChoicesResponse = chatService.generateChoices(chatId = chatId, turnId = turnId, userId = userId)

    @Operation(
        summary = "AI 응답 재생성 스트리밍",
        description = "마지막 턴의 AI 출력을 같은 사용자 입력으로 다시 생성해 교체하고 SSE로 스트리밍합니다(스펙 §4-3-9, 리롤이 아니라 재생성). " +
            "연결이 끊겨도 생성은 계속되며 started에는 UUID generationId가 포함됩니다. 이어쓰기와 동일하게 started, token, completed 순서로 전달되며, completed에는 교체된 aiOutput 전체와 선택지가 포함됩니다. " +
            "새 턴을 추가하지 않고 마지막 턴의 본문·선택지만 교체하므로 사용자 입력과 턴 수(turnCount)는 변하지 않습니다. " +
            "이전 출력·선택지는 덮어쓰기 직전 버전 이력(story_message_versions, V37)에 보존되며, 상세 조회·completed에는 활성본만 실립니다. " +
            "요청 turnId가 서버의 마지막 턴과 다르면 409로 거절합니다.",
    )
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "SSE 스트리밍 시작 성공",
                content = [
                    Content(
                        mediaType = MediaType.TEXT_EVENT_STREAM_VALUE,
                        schema = Schema(
                            type = "string",
                            example = "event: started\ndata: {\"chatId\":\"3f2504e0-4f89-41d3-9a0c-0305e82c3301\",\"generationId\":\"8cbb9623-bc5e-478b-85a4-614c73f18e75\"}\n\nevent: token\ndata: {\"text\":\"검\"}\n\nevent: completed\ndata: {\"chatId\":\"3f2504e0-4f89-41d3-9a0c-0305e82c3301\",\"turnId\":3,\"aiOutput\":\"검사장은 한순간 숨소리조차 사라진 듯 조용해졌다.\",\"choices\":[\"주변을 살핀다.\"]}\n\n",
                        ),
                    ),
                ],
            ),
            ApiResponse(
                responseCode = "400",
                description = "요청 값이 올바르지 않음(turnId 누락·비양수, 게스트의 X-Manyak-Device-Id 헤더 누락 포함)",
                // SSE 엔드포인트(produces=text/event-stream)지만 에러는 동기 application/json 바디로 나가므로 mediaType을 명시한다.
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "401",
                description = "게스트 허용 경로의 만료·위조 토큰과 관리자 토큰(UNAUTHORIZED). 토큰이 없으면 게스트로 처리합니다. SSE를 열기 전 동기 JSON으로 응답합니다.",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "402",
                description = "이프 잔액 부족(회원) 또는 게스트 체험 한도 소진. SSE를 열기 전 동기 JSON으로 응답합니다.",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "403",
                description = "회원 소유 채팅에 소유자가 아닌 요청(토큰 누락·타 회원).",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "404",
                description = "채팅을 찾을 수 없거나 재생성할 턴이 없음(턴 0개)",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "409",
                description = "CHAT_TURN_IN_PROGRESS: 생성 중, CHAT_TURN_STALE: 마지막 턴 불일치, CHAT_ENDED: 엔딩 도달 채팅",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE: 생성 상태 Redis 획득 오류. 과금 없음", content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))]),
        ],
    )
    @PostMapping(
        "/chats/{chatId}/turns/regenerate/stream",
        produces = [MediaType.TEXT_EVENT_STREAM_VALUE],
    )
    fun regenerateChatTurn(
        @Parameter(description = "채팅 ID(공개 식별자)")
        @PathVariable chatId: String,
        @Valid @RequestBody request: RegenerateChatRequest,
        // 게스트 허용 인증: 유효 앱 토큰이면 로그인 사용자 내부 id, 토큰이 없으면 게스트(null). 무효 토큰은 필터가 401로 끝낸다.
        @CurrentUserId userId: Long?,
        // 게스트 체험 한도 판정용(스펙 §4-3-7). 회원 요청은 사용하지 않는다.
        @RequestHeader(value = RequestCorrelationFilter.HEADER_DEVICE_ID, required = false) deviceId: String?,
        response: HttpServletResponse,
    ): SseEmitter {
        // 이어쓰기와 동일하게 SSE 본문 charset을 UTF-8로 고정한다(한글 깨짐 방지).
        response.contentType = "${MediaType.TEXT_EVENT_STREAM_VALUE};charset=UTF-8"
        return try {
            chatService.regenerateChatTurn(chatId = chatId, request = request, userId = userId, deviceId = deviceId)
        } catch (exception: InsufficientCreditException) {
            // 선차감은 스트림을 열기 전에 동기로 수행되므로 잔액 부족은 여기로 전파된다. 402로 변환한다(§4-3-7).
            throw CodedResponseStatusException(
                HttpStatus.PAYMENT_REQUIRED,
                ApiErrorCodes.INSUFFICIENT_CREDIT,
                "이프가 부족합니다.",
                exception,
            )
        }
    }
    @Operation(summary = "채팅 입력 수정", description = "대상 턴부터 숨기고 새 입력으로 생성합니다. 엔딩에 도달한 채팅도 허용하며 과금과 체험은 이어쓰기와 같습니다.")
    @ApiResponses(
        value = [
            ApiResponse(responseCode = "200", description = "SSE 스트리밍 시작 성공", content = [Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE)]),
            ApiResponse(
                responseCode = "401",
                description = "게스트 허용 경로의 만료·위조 토큰과 관리자 토큰(UNAUTHORIZED). 토큰이 없으면 게스트로 처리합니다. SSE를 열기 전 동기 JSON으로 응답합니다.",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "400",
                description = "요청 값이 올바르지 않음(turnId 누락·0 이하, userInput 공백·3,001자 이상, userSource 허용값 밖, 게스트의 X-Manyak-Device-Id 헤더 누락)",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "402",
                description = "INSUFFICIENT_CREDIT: 회원의 이프 부족, GUEST_TRIAL_LIMIT_EXCEEDED: 게스트의 턴 체험 소진. SSE를 열기 전 동기 JSON으로 응답합니다.",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "403",
                description = "정지 계정 또는 채팅 소유자가 아님",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "404",
                description = "채팅이 없거나 삭제됨, 턴이 없거나 숨긴 턴",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(
                responseCode = "409",
                description = "CHAT_TURN_IN_PROGRESS: 같은 채팅의 이어쓰기, 재생성, 입력 수정이 생성 중",
                content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))],
            ),
            ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE: 생성 상태 Redis 획득 오류. 과금 없음", content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ApiErrorResponse::class))]),
        ],
    )
    @PostMapping(
        "/chats/{chatId}/turns/edit/stream",
        produces = [MediaType.TEXT_EVENT_STREAM_VALUE],
    )
    fun editChatTurn(
        @Parameter(description = "채팅 ID(공개 식별자)")
        @PathVariable chatId: String,
        @Valid @RequestBody request: EditChatRequest,
        // 게스트 허용 인증: 유효 앱 토큰이면 로그인 사용자 내부 id, 토큰이 없으면 게스트(null). 무효 토큰은 필터가 401로 끝낸다.
        @CurrentUserId userId: Long?,
        // 게스트 체험 한도 판정용(스펙 §4-3-7). 회원 요청은 사용하지 않는다.
        @RequestHeader(value = RequestCorrelationFilter.HEADER_DEVICE_ID, required = false) deviceId: String?,
        response: HttpServletResponse,
    ): SseEmitter {
        // 이어쓰기와 동일하게 SSE 본문 charset을 UTF-8로 고정한다(한글 깨짐 방지).
        response.contentType = "${MediaType.TEXT_EVENT_STREAM_VALUE};charset=UTF-8"
        return try {
            chatService.editChatTurn(chatId = chatId, request = request, userId = userId, deviceId = deviceId)
        } catch (exception: InsufficientCreditException) {
            // 선차감은 스트림을 열기 전에 동기로 수행되므로 잔액 부족은 여기로 전파된다. 402로 변환한다(§4-3-7).
            throw CodedResponseStatusException(
                HttpStatus.PAYMENT_REQUIRED,
                ApiErrorCodes.INSUFFICIENT_CREDIT,
                "이프가 부족합니다.",
                exception,
            )
        }
    }
}
