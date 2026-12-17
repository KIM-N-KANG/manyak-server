-- KNK-2497: 제공 장르 "감금"을 비활성한다. 행을 지우지 않아 기존 세션 참조와 스토리 장르 문자열은 그대로다.
-- 같은 이름의 CUSTOM 행과 인물 특징은 대상이 아니다. 되돌릴 때는 같은 조건으로 is_active = TRUE를 새 마이그레이션으로 낸다.
UPDATE story_creation_tags
SET is_active = FALSE, featured_order = NULL, updated_at = now()
WHERE tag_source = 'PREDEFINED' AND tag_type = 'GENRE' AND normalized_name = '감금';
