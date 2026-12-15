package com.knk.manyak.story.block

import java.util.UUID

/** 새 차단 행을 만든 트랜잭션에서 발행한다(MODERATION 4-1-16). 운영 알림에 쓰는 값만 담고 회원 정보는 싣지 않는다. */
data class AuthorBlockedEvent(val blockId: UUID, val storyPublicId: UUID, val storyTitle: String)
