-- 채팅 공유 검수(KNK-2500, CHAT BACKEND 3-2-5, 4-1-9, 결정 31). 추가만 하므로 이전 이미지가 그대로 동작한다.
-- 기본값이 PENDING이라 기존 공유와 롤링 배포 중 이전 이미지가 만든 공유도 검수 대상이 되고, 결과 전까지 닫힌다.
ALTER TABLE story_chat_shares
    ADD COLUMN review_status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    ADD CONSTRAINT ck_story_chat_shares_review_status
        CHECK (review_status IN ('PENDING', 'APPROVED', 'REJECTED', 'FAILED')),
    ADD COLUMN reviewed_hash CHAR(64),
    ADD COLUMN review_attempt INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN review_retry_count INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN review_next_attempt_at TIMESTAMPTZ,
    ADD COLUMN review_dispatched_at TIMESTAMPTZ,
    ADD COLUMN review_held_at TIMESTAMPTZ,
    ADD COLUMN review_error_code VARCHAR(40),
    ADD COLUMN review_rules JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN reviewed_at TIMESTAMPTZ;

COMMENT ON COLUMN story_chat_shares.review_status IS '공유 검수 상태(PENDING, APPROVED, REJECTED, FAILED). APPROVED이고 해시가 같을 때만 열람 가능';
COMMENT ON COLUMN story_chat_shares.reviewed_hash IS '승인 때 검수한 공유 턴 내용의 SHA-256';
COMMENT ON COLUMN story_chat_shares.review_attempt IS '검수 선점 회차. 결과 반영 때 일치해야 함';
COMMENT ON COLUMN story_chat_shares.review_retry_count IS '일시 실패 재시도 횟수';
COMMENT ON COLUMN story_chat_shares.review_next_attempt_at IS '다음 재시도 시각';
COMMENT ON COLUMN story_chat_shares.review_dispatched_at IS '검수 선점 시각(임대)';
COMMENT ON COLUMN story_chat_shares.review_held_at IS '재시도를 다 쓰고 보류한 시각';
COMMENT ON COLUMN story_chat_shares.review_error_code IS '검수 실패와 보류 원인 코드';
COMMENT ON COLUMN story_chat_shares.review_rules IS '반려 규칙 코드와 경로. AI 사유 문장은 저장하지 않음';
COMMENT ON COLUMN story_chat_shares.reviewed_at IS '검수 판정 시각';

CREATE INDEX idx_story_chat_shares_review_pending ON story_chat_shares(id)
    WHERE review_status = 'PENDING' AND review_held_at IS NULL;
