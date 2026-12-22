package com.knk.manyak.chat.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import tools.jackson.databind.json.JsonMapper

class ChatTurnAiClientSerializationTests {

    private val objectMapper = JsonMapper.builder().build()

    @Test
    fun `회원 공개 식별자와 청구 모델은 snake case로 직렬화하고 게스트 user_id는 null이다`() {
        val user = "00000000-0000-4000-8000-000000000001"
        val member = objectMapper.readTree(objectMapper.writeValueAsString(sampleRequest().copy(userId = user, modelTier = "AURORA")))
        assertEquals(user, member["user_id"].asText())
        assertEquals("AURORA", member["model_tier"].asText())
        assertFalse(member.has("userId"))
        assertFalse(member.has("modelTier"))
        val guest = objectMapper.readTree(objectMapper.writeValueAsString(sampleRequest()))
        assertTrue(guest["user_id"].isNull)
        assertEquals("LITE", guest["model_tier"].asText())
        assertTrue(guest.has("long_response"))
        assertFalse(guest["long_response"].asBoolean())
    }

    @Test fun `긴 출력 분량은 long_response true로 직렬화한다`() {
        val json = objectMapper.readTree(objectMapper.writeValueAsString(sampleRequest().copy(longResponse = true)))
        assertTrue(json["long_response"].asBoolean())
        assertFalse(json.has("longResponse"))
    }

    @Test
    fun `슬롯은 snake case로 보내고 호환 플래그는 보내지 않는다`() {
        val json = objectMapper.readTree(objectMapper.writeValueAsString(sampleRequest().copy(
            imageSlots = listOf(ChatImageSlot("chat-images/id/1-test.webp", "https://s3.test/signed", "https://cdn.test/chat-images/id/1-test.webp")),
        )))
        assertEquals("https://s3.test/signed", json["image_slots"][0]["upload_url"].asText())
        assertTrue(json["image_slots"][0].has("public_url"))
        assertFalse(json.has("generate_child_image"))
    }

    @Test
    fun `채팅 턴 요청은 snake case 필드명으로 직렬화한다`() {
        val json = objectMapper.writeValueAsString(sampleRequest())

        assertTrue(json.contains(""""genre":"판타지""""))
        assertTrue(json.contains(""""story_settings""""))
        assertTrue(json.contains(""""world_setting":"마법 아카데미가 존재하는 세계""""))
        assertTrue(json.contains(""""character_setting":"강진우, 무속성 판정을 받은 1학년""""))
        assertTrue(json.contains(""""user_role_setting":"무속성 신입생""""))
        assertTrue(json.contains(""""rule_setting":"마법은 속성 발현으로만 사용할 수 있다.""""))
        assertTrue(json.contains(""""start_settings""""))
        assertTrue(json.contains(""""start_situation":"적성 검사가 시작된다.""""))
        assertTrue(json.contains(""""user_input":"마법수정에 손을 올린다.""""))
        assertTrue(json.contains(""""summary":""""))
        assertFalse(json.contains("storySettings"))
        assertFalse(json.contains("startSettings"))
        assertFalse(json.contains("userRole"))
        assertFalse(json.contains("userInput"))
        assertFalse(json.contains("startSituation"))
    }

    @Test
    fun `인물 이미지 매핑을 character_images 배열로 직렬화한다`() {
        val json = objectMapper.writeValueAsString(
            sampleRequest().copy(
                characterImages = listOf(
                    ChatCharacterImage(name = "강진우", imageName = "강진우_기본", imageUrl = "https://cdn.test/characters/generated/s/a.webp"),
                ),
            ),
        )

        assertTrue(json.contains(""""character_images":[{"""))
        assertTrue(json.contains(""""name":"강진우""""))
        // 인물별 여러 장(KNK-1126)이라 이름으로 골라야 한다 — 키는 계약대로 snake_case다.
        assertTrue(json.contains(""""image_name":"강진우_기본""""))
        assertTrue(json.contains(""""image_url":"https://cdn.test/characters/generated/s/a.webp""""))
        assertFalse(json.contains("imageUrl"))
        assertFalse(json.contains("characterImages"))
    }

    @Test
    fun `인물 이미지가 없으면 빈 배열로 직렬화한다`() {
        // AI 구버전은 이 필드를 무시하면 그만이고, 신버전은 빈 배열을 매핑 없음으로 읽는다(하위호환).
        val json = objectMapper.writeValueAsString(sampleRequest())

        assertTrue(json.contains(""""character_images":[]"""))
    }

    @Test
    fun `history의 role은 대문자로 직렬화한다`() {
        val json = objectMapper.writeValueAsString(sampleRequest())

        assertTrue(json.contains(""""role":"USER""""))
        assertTrue(json.contains(""""role":"ASSISTANT""""))
        assertFalse(json.contains(""""role":"user""""))
        assertFalse(json.contains(""""role":"assistant""""))
    }

    @Test
    fun `completed 결과의 aiOutput과 choices를 역직렬화한다`() {
        val result = objectMapper.readValue(
            """
            {
              "aiOutput": "검사장은 한순간 숨소리조차 사라진 듯 조용해졌다.",
              "choices": ["주변을 살핀다.", "앞으로 나선다.", "자리를 벗어난다."]
            }
            """.trimIndent(),
            ChatTurnAiResult::class.java,
        )

        assertEquals("검사장은 한순간 숨소리조차 사라진 듯 조용해졌다.", result.aiOutput)
        assertEquals(listOf("주변을 살핀다.", "앞으로 나선다.", "자리를 벗어난다."), result.choices)
    }

    @Test
    fun `completed 결과의 turnKind는 누락과 null이면 STORY다`() {
        // KNK-2501. 직접 역직렬화하는 경로에서도 위기 안내 판정이 없으면 이야기 턴으로 본다.
        val missing = objectMapper.readValue("""{"aiOutput":"a","choices":[]}""", ChatTurnAiResult::class.java)
        val explicitNull = objectMapper.readValue("""{"aiOutput":"a","choices":[],"turnKind":null}""", ChatTurnAiResult::class.java)
        val crisis = objectMapper.readValue("""{"aiOutput":"a","choices":[],"turnKind":"CRISIS_NOTICE"}""", ChatTurnAiResult::class.java)

        assertEquals(ChatTurnKind.STORY, missing.turnKind)
        assertEquals(ChatTurnKind.STORY, explicitNull.turnKind)
        assertEquals(ChatTurnKind.CRISIS_NOTICE, crisis.turnKind)
    }

    private fun sampleRequest() =
        ChatTurnAiRequest(
            genre = "판타지",
            storySettings = ChatTurnStorySettings(
                worldSetting = "마법 아카데미가 존재하는 세계",
                characterSetting = "강진우, 무속성 판정을 받은 1학년",
                userRoleSetting = "무속성 신입생",
                ruleSetting = "마법은 속성 발현으로만 사용할 수 있다.",
            ),
            startSettings = ChatTurnStartSettings(
                name = "강진우",
                prologue = "마법 세계에서 당신은 호아킨 아카데미의 1학년으로 입학했다.",
                startSituation = "적성 검사가 시작된다.",
            ),
            history = listOf(
                ChatHistoryMessage(ChatMessageRole.USER, "이름은 강진우야."),
                ChatHistoryMessage(ChatMessageRole.ASSISTANT, "강진우라는 이름이 기록판에 새겨졌다."),
            ),
            userInput = "마법수정에 손을 올린다.",
            summary = "",
        )
    @Test fun `주인공 이름은 snake case이며 기존 요청 기본값은 빈 문자열이다`() {
        val request = sampleRequest()
        val old = objectMapper.readTree(objectMapper.writeValueAsString(request))
        assertEquals("", old.path("story_settings").path("protagonist_name").asText())
        val named = request.copy(storySettings = request.storySettings.copy(protagonistName = "민우"))
        val json = objectMapper.readTree(objectMapper.writeValueAsString(named))
        assertEquals("민우", json.path("story_settings").path("protagonist_name").asText())
        assertFalse(json.path("story_settings").has("protagonistName"))
    }
}
