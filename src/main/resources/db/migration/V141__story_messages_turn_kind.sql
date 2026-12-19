-- KNK-2501: 위기 안내 턴 표시. NULL은 이야기 턴(STORY)이다. 기존 행은 모두 이야기 턴이라 채우지 않는다(expand).
ALTER TABLE story_messages ADD COLUMN turn_kind VARCHAR(20);

ALTER TABLE story_messages
    ADD CONSTRAINT chk_story_messages_turn_kind CHECK (turn_kind IS NULL OR turn_kind IN ('STORY', 'CRISIS_NOTICE'));

COMMENT ON COLUMN story_messages.turn_kind IS '턴 종류. NULL은 이야기 턴(STORY), CRISIS_NOTICE는 위기 안내 턴(선택지 생성 안 함, 턴 비용 환불)';
