package com.knk.manyak.chat.dto

/** 채팅 공유 검수 상태(CHAT BACKEND 3-2-5). `APPROVED`이고 해시가 같을 때만 열람할 수 있다. */
enum class ChatShareReviewStatus { PENDING, APPROVED, REJECTED, FAILED }

/** 반려된 공유의 위반 경로와 규칙 코드. AI 사유 문장은 담지 않는다. */
data class ChatShareReviewRule(val path: String = "", val rule: String = "")
