package com.knk.manyak.chat.client

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.knk.manyak.global.observability.AiTraceLink
import com.knk.manyak.global.observability.aicall.AiCallMeta

/**
 * 백엔드 → AI 서비스 채팅 턴 생성 계약.
 *
 * AI 서버는 토큰을 멀티-char 청크로 스트리밍한 뒤 최종 결과를 전달한다.
 * 본 인터페이스는 그 계약을 코드로 고정하며, 청크는 [onToken] 콜백으로 발행하고
 * 최종 결과를 [ChatTurnAiResult]로 반환한다.
 */
interface ChatTurnAiClient {
    /**
     * 채팅 턴을 생성한다. 생성 도중 토큰 청크가 [onToken]으로 순차 발행되고,
     * 생성이 끝나면 누적된 [ChatTurnAiResult.aiOutput]과 선택지를 반환한다.
     *
     * [traceLink]는 Langfuse trace를 스토리 여정으로 묶는 도메인 연결 식별자다(KNK-751).
     * MDC 상관관계 헤더와 달리 도메인 값이라 호출부가 인자로 넘긴다.
     *
     * [deadline]은 요청 접수부터 큐 대기를 포함한 생성 마감이다. 도달하면 upstream을 취소한다.
     *
     * [onCharacterImage]는 AI가 스트리밍 도중 인물 태그를 감지해 보내는 `character_image` 이벤트를 받는다(KNK-943).
     * 기본값이 no-op이라, 이 이벤트를 보내지 않는 AI 구버전·스텁에서도 계약이 그대로 성립한다.
     */
    fun streamTurn(
        request: ChatTurnAiRequest,
        traceLink: AiTraceLink = AiTraceLink(),
        deadline: java.time.Instant? = null,
        onCharacterImage: (ChatCharacterImageEvent) -> Unit = {},
        onToken: (String) -> Unit,
    ): ChatTurnAiResult

    /**
     * 방금 생성된 본문([aiOutput])과 턴 재료로 다음 행동 선택지 3개를 생성한다(동기 REST, 스펙 §5-3-5).
     * 선택지 생성은 채팅 턴에서 분리된 별도 호출이라 SSE가 아니라 단발 JSON 응답이다.
     */
    fun generateChoices(
        request: ChatTurnAiRequest,
        aiOutput: String,
        traceLink: AiTraceLink = AiTraceLink(),
    ): ChatChoicesResult
}

/** AI 선택지 생성 응답. 다음 행동 후보 3개와 호출 meta를 담는다(§5-3-5). */
data class ChatChoicesResult(
    val choices: List<String>,
    val meta: AiCallMeta? = null,
)

/**
 * 채팅 턴 생성 요청. 프로퍼티명은 camelCase로 두고, AI 계약에 맞춰
 * JSON 필드명만 [JsonProperty]로 snake_case에 매핑한다.
 *
 * 오프닝은 [startSettings]로만 전달하며 [history]에는 포함하지 않는다.
 */
data class ChatTurnAiRequest(
    @JsonProperty("user_id") val userId: String? = null,
    @JsonProperty("model_tier") val modelTier: String = "LITE",
    @JsonProperty("long_response") val longResponse: Boolean = false,
    val genre: String,
    @JsonProperty("story_settings")
    val storySettings: ChatTurnStorySettings,
    @JsonProperty("start_settings")
    val startSettings: ChatTurnStartSettings,
    val history: List<ChatHistoryMessage>,
    @JsonProperty("user_input")
    val userInput: String,
    val summary: String,

    // 인물 이름 → 이미지 URL 매핑(스펙 §5-3-4, KNK-943). 백엔드가 story_characters에서 조회해 싣고,
    // AI는 이 매핑이 있어야 본문의 인물 태그를 character_image 이벤트로 치환할 수 있다.
    // 이미지가 없는 인물은 애초에 담지 않는다 — URL 없는 태그를 만들 수 없어야 한다.
    @JsonProperty("character_images")
    val characterImages: List<ChatCharacterImage> = emptyList(),

    // 사용자 입력의 출처(choice | edited_choice | typed). 프론트가 준 값을 서버가 추론 없이 통과시키기만 한다(KNK-751).
    // 없으면 필드를 통째로 생략해, 값을 모를 때 AI가 임의 기본값으로 오해하지 않게 한다.
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("user_source")
    val userSource: String? = null,

    // 주요 사건·엔딩 런타임 재료(스펙 §5-3-4, D11). 전부 선택 필드이며, 재료가 없으면 빈 값으로 하위호환된다.
    // main_events: 스토리의 주요 사건 전체. target_main_event: 현재 목표 사건 상태(백엔드가 되돌려 실음).
    // occurred_main_event_names: 이미 완결된 사건 이름들. endings: min_turns 충족·미도달 엔딩 후보만.
    @JsonProperty("main_events")
    val mainEvents: List<ChatTurnMainEvent> = emptyList(),
    @JsonProperty("target_main_event")
    val targetMainEvent: ChatTurnTargetMainEvent? = null,
    @JsonProperty("occurred_main_event_names")
    val occurredMainEventNames: List<String> = emptyList(),
    val endings: List<ChatTurnEnding> = emptyList(),
    @JsonProperty("image_slots")
    val imageSlots: List<ChatImageSlot> = emptyList(),
)

/** 실시간 이미지 업로드 슬롯. 와이어 키는 snake_case다. */
data class ChatImageSlot(
    val key: String,
    @JsonProperty("upload_url") val uploadUrl: String,
    @JsonProperty("public_url") val publicUrl: String,
)

/** 채팅 요청에 싣는 인물-이미지 매핑 한 건(스펙 §5-3-4). */
data class ChatCharacterImage(
    val name: String,
    // 인물 이미지 여러 장(KNK-1126) — 같은 name의 항목이 여러 개 실리므로 AI가 이름으로 골라야 한다.
    // `{인물이름}_{접미}` 형식이며 접미가 표정·상황이다. 고르는 판정은 AI 서버 몫(KNK-1199)이다.
    @JsonProperty("image_name")
    val imageName: String,
    @JsonProperty("image_url")
    val imageUrl: String,
)

/**
 * AI가 스트리밍 중 발행하는 `character_image` 이벤트(스펙 §5-3-4, KNK-943).
 * 백엔드는 검증·변환 없이 프론트에 그대로 중계한다 — 매핑 자체를 백엔드가 보냈으므로 URL은 이미 검증된 값이다.
 */
data class ChatCharacterImageEvent(
    val name: String,
    val imageUrl: String,
)

data class ChatTurnMainEvent(
    val name: String,
    val description: String,
    @JsonProperty("key_sentence")
    val keySentence: String,
)

data class ChatTurnTargetMainEvent(
    val name: String,
    @JsonProperty("progress_turns")
    val progressTurns: Int,
)

data class ChatTurnEnding(
    val name: String,
    @JsonProperty("achievement_condition")
    val achievementCondition: String,
    val epilogue: String,
)

data class ChatTurnStorySettings(
    @JsonProperty("world_setting")
    val worldSetting: String,
    @JsonProperty("character_setting")
    val characterSetting: String,
    @JsonProperty("user_role_setting")
    val userRoleSetting: String,
    @JsonProperty("rule_setting")
    val ruleSetting: String,
    @JsonProperty("protagonist_name")
    val protagonistName: String = "",
)

data class ChatTurnStartSettings(
    val name: String,
    val prologue: String,
    @JsonProperty("start_situation")
    val startSituation: String,
)

/** 과거 대화 한 턴. role은 대문자(USER/ASSISTANT)로 직렬화한다. */
data class ChatHistoryMessage(
    val role: ChatMessageRole,
    val content: String,
)

enum class ChatMessageRole {
    USER,
    ASSISTANT,
}

/**
 * AI completed 이벤트 결과. aiOutput 전체와 다음 행동 선택지, 그리고 호출 meta를 담는다.
 *
 * chat meta는 completed 이벤트에 실려 오므로, client가 도메인 [AiCallMeta]로 정규화해 함께 전달한다.
 * AI가 meta를 내려주지 않으면(stub 등) null이다.
 */
data class ChatTurnAiResult(
    val aiOutput: String,
    val choices: List<String>,
    val meta: AiCallMeta? = null,

    // AI 판정 결과(스펙 §5-3-4). 백엔드가 턴 저장 트랜잭션에서 채팅 상태에 반영한다(D11).
    // targetMainEvent: 이번 턴 이후 목표 사건 상태(없거나 완결 직후는 null). occurredMainEventName: 이번 턴 완결된 사건 1건.
    // endingName: 이번 턴이 엔딩 응답이면 도달한 엔딩 이름.
    val targetMainEvent: ChatTurnTargetMainEventResult? = null,
    val occurredMainEventName: String? = null,
    val endingName: String? = null,
    @com.fasterxml.jackson.annotation.JsonSetter(nulls = com.fasterxml.jackson.annotation.Nulls.AS_EMPTY)
    val characterImages: List<ChatCharacterImageEvent> = emptyList(),
    // 턴 종류(KNK-2501). completed의 turnKind가 최종 판정이며 누락과 모르는 값은 STORY다.
    // 직접 역직렬화될 때도 누락과 null을 STORY(@JsonEnumDefaultValue)로 채운다.
    @com.fasterxml.jackson.annotation.JsonSetter(nulls = com.fasterxml.jackson.annotation.Nulls.AS_EMPTY)
    val turnKind: ChatTurnKind = ChatTurnKind.STORY,
)

/**
 * 채팅 턴 종류(KNK-2501, AI 계약 KNK-2496). 위기 안내 턴은 이야기를 진행하지 않는 안전 안내라
 * 선택지를 만들지 않고 턴 비용을 받지 않는다.
 */
enum class ChatTurnKind {
    @com.fasterxml.jackson.annotation.JsonEnumDefaultValue
    STORY,
    CRISIS_NOTICE,
    ;

    companion object {
        /** 와이어 값을 읽는다. 누락, null, 모르는 값은 모두 STORY다(AI 선배포와 새 값 추가에 안전). */
        fun fromWire(value: String?): ChatTurnKind = entries.firstOrNull { it.name == value } ?: STORY
    }
}

data class ChatTurnTargetMainEventResult(
    val name: String,
    val progressTurns: Int,
)

/** 생성 마감으로 AI 스트림의 upstream 구독을 취소했음을 호출부에 알린다. */
class ChatTurnGenerationDeadlineException : RuntimeException("chat turn generation deadline exceeded")
