-- 간편 제작 공개 검수(KNK-2478, MODERATION 4-1-14, 6-2 마이그레이션 2~4). 추가만 하므로 이전 이미지가 그대로 동작한다.

-- 2) 스토리의 공개 검수 표시. 값이 있으면 공개 여부가 거짓이다. REQUIRED, REJECTED는 비공개일 때만 둔다.
ALTER TABLE stories
    ADD COLUMN publish_review_status VARCHAR(20),
    ADD CONSTRAINT ck_stories_publish_review_status
        CHECK (publish_review_status IN ('PENDING', 'REQUIRED', 'REJECTED')),
    ADD CONSTRAINT ck_stories_publish_review_private
        CHECK (publish_review_status IS NULL OR publish_review_status = 'PENDING' OR visibility = 'PRIVATE');

COMMENT ON COLUMN stories.publish_review_status IS '간편 제작 공개 검수 표시(PENDING, REQUIRED, REJECTED). 값이 있으면 다른 사용자에게 공개되지 않음';

-- 3) 제출본 종류 PUBLISH. 게스트 소유 스토리와 탈퇴 정리 뒤의 공개 검수는 회원이 없다.
ALTER TABLE story_submissions DROP CONSTRAINT IF EXISTS story_submissions_kind_check;
ALTER TABLE story_submissions
    ADD CONSTRAINT story_submissions_kind_check CHECK (kind IN ('CREATE', 'UPDATE', 'PUBLISH')),
    ALTER COLUMN user_id DROP NOT NULL,
    ADD CONSTRAINT ck_story_submissions_owner CHECK (kind = 'PUBLISH' OR user_id IS NOT NULL),
    ADD COLUMN content_hash CHAR(64),
    ADD CONSTRAINT ck_story_submissions_content_hash CHECK (content_hash IS NULL OR kind = 'PUBLISH'),
    ADD COLUMN backfill BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT ck_story_submissions_backfill CHECK (NOT backfill OR kind = 'PUBLISH');

COMMENT ON COLUMN story_submissions.user_id IS '소유 회원. 공개 검수(PUBLISH)는 접수 시점의 스토리 소유 회원이며 게스트 소유와 탈퇴 정리 뒤는 NULL';
COMMENT ON COLUMN story_submissions.content_hash IS '공개 검수 접수 때 검수 대상 필드로 계산한 v1 SHA-256. 내용이 같은 반려 재사용 판정';
COMMENT ON COLUMN story_submissions.backfill IS '일괄 검수 채우기 작업이 넣은 공개 검수 행. 선점은 거짓인 행을 먼저';

-- 선점은 일괄 검수 행이 아닌 행을 먼저, 같은 값끼리는 id 순으로 고른다.
DROP INDEX IF EXISTS ix_story_submissions_claim;
CREATE INDEX ix_story_submissions_claim ON story_submissions(backfill, id, next_attempt_at, dispatched_at)
    WHERE status = 'PENDING' AND held_at IS NULL;

-- 4) 검수받은 적 없는 간편 제작 비공개본은 공개 전환 때 검수하도록 REQUIRED로 채운다.
-- publish_review_status IS NULL 조건이라 다시 실행해도 이미 채운 행과 승인으로 지운 행을 건드리지 않는다.
UPDATE stories s SET publish_review_status = 'REQUIRED'
WHERE s.visibility = 'PRIVATE' AND s.deleted_at IS NULL AND s.publish_review_status IS NULL
  AND EXISTS (SELECT 1 FROM story_creation_sessions c
              WHERE c.story_id = s.id AND c.status = 'STORY_CREATED')
  AND NOT EXISTS (SELECT 1 FROM story_submissions m
                  WHERE m.story_id = s.id AND m.status = 'APPROVED');
