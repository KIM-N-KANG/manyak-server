-- KNK-2476: 작성자 차단(MODERATION 3-2-4). 회원 한 명이 작성자 한 명을 차단한 관계를 한 행에 저장한다.
-- 추가만 하는 마이그레이션이라 이전 이미지는 이 테이블을 읽지 않고 그대로 동작한다(MODERATION 6-2).

CREATE TABLE user_blocks (
    id BIGSERIAL PRIMARY KEY,
    -- 내 차단 목록 항목과 해제 경로의 blockId. 작성자의 회원 식별자 대신 이 값만 외부에 나간다.
    public_id UUID NOT NULL,
    -- 차단한 회원과 차단된 작성자. 회원 행이 물리 삭제되면 함께 지운다(탈퇴는 상태 변경이라 탈퇴 트랜잭션이 직접 지운다).
    blocker_user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    blocked_user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    -- 차단을 요청한 기준 스토리. 운영 알림과 스토리별 집계에만 쓰고 스토리가 물리 삭제되면 NULL로 둔다.
    story_id BIGINT REFERENCES stories(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT uq_user_blocks_public_id UNIQUE (public_id),
    -- 쌍당 한 행. 동시 차단 요청은 이 제약으로 한 행만 남고 늦은 쪽은 기존 행으로 응답한다.
    -- 선두 컬럼이 차단한 회원이라 조회 경로의 노출 제외(NOT EXISTS)도 이 인덱스를 쓴다.
    CONSTRAINT uq_user_blocks_pair UNIQUE (blocker_user_id, blocked_user_id),
    CONSTRAINT ck_user_blocks_not_self CHECK (blocker_user_id <> blocked_user_id)
);

-- 내 차단 목록의 키셋 페이지(차단 시각 내림차순, 같으면 public_id 내림차순).
CREATE INDEX ix_user_blocks_blocker_created ON user_blocks (blocker_user_id, created_at DESC, public_id DESC);
-- 탈퇴한 작성자가 받은 차단의 정리.
CREATE INDEX ix_user_blocks_blocked ON user_blocks (blocked_user_id);
