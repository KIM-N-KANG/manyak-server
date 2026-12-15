-- 이전 이미지로 롤백하는 동안 승인된 공개 검수(PUBLISH) 행을 임시로 보관하는 테이블(MODERATION 3-2, 6-6).
-- 평소에는 비어 있고 앱 코드와 이전 이미지는 이 테이블을 읽거나 쓰지 않는다. 옮기고 되돌리는 일은 운영 DB 절차로만 한다.
--
-- 열은 story_submissions와 같은 이름, 타입, 순서다(LIKE). 되돌릴 때 열 목록을 그대로 쓰기 위해서다.
-- story_submissions에 열을 더하면 이 테이블에도 같은 순서로 더한다.
-- 기본값, 체크 제약, 외래 키는 복사하지 않는다. 행은 story_submissions에서 그대로 옮겨 오므로 값은 이미 검증돼 있다.
-- 외래 키를 두지 않는 이유: 롤백 동안 이전 이미지가 회원 탈퇴와 스토리 삭제를 처리하므로 users, stories를 참조하면
-- 그 삭제가 이 테이블 때문에 막히거나 연쇄로 보관 행이 사라진다. 대신 되돌릴 때 탈퇴 회원은 user_id를 비우고,
-- 사라진 스토리의 행은 되돌리지 않고 지운다.
CREATE TABLE story_submissions_publish_archive (LIKE story_submissions);

ALTER TABLE story_submissions_publish_archive
    ADD CONSTRAINT pk_story_submissions_publish_archive PRIMARY KEY (id);

COMMENT ON TABLE story_submissions_publish_archive IS '이전 이미지 롤백 동안 승인된 공개 검수 행의 임시 보관. 평소 비어 있음';
