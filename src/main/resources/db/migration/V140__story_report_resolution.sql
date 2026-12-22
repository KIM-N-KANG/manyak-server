-- KNK-2503: 신고 처리 상태(MODERATION 3-2-8, 결정 21).
-- expand만 한다. 이전 버전이 접수한 신고는 세 컬럼이 NULL(미처리)로 들어간다.
ALTER TABLE story_reports
    ADD COLUMN resolved_at timestamptz,
    ADD COLUMN resolution varchar(20),
    ADD COLUMN resolved_by_user_id bigint REFERENCES users(id),
    ADD CONSTRAINT chk_story_reports_resolution CHECK (
        (resolved_at IS NULL AND resolution IS NULL AND resolved_by_user_id IS NULL)
        OR (resolved_at IS NOT NULL AND resolved_by_user_id IS NOT NULL AND resolution IS NOT NULL
            AND resolution IN ('TAKEN_DOWN', 'NO_VIOLATION', 'STORY_DELETED'))
    );

-- 미처리 목록과 12시간 초과 미처리 집계(관리자 목록, 운영 점검).
CREATE INDEX idx_story_reports_open ON story_reports (created_at) WHERE resolved_at IS NULL;
