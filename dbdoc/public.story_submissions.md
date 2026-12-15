# public.story_submissions

## Description

일반 제작 등록·수정 검수 제출본. 승인 전 라이브와 분리

## Columns

| Name | Type | Default | Nullable | Children | Parents | Comment |
| ---- | ---- | ------- | -------- | -------- | ------- | ------- |
| id | bigint | nextval('story_submissions_id_seq'::regclass) | false |  |  |  |
| public_id | uuid |  | false |  |  |  |
| user_id | bigint |  | true |  | [public.users](public.users.md) | 소유 회원. 공개 검수(PUBLISH)는 접수 시점의 스토리 소유 회원이며 게스트 소유와 탈퇴 정리 뒤는 NULL |
| story_id | bigint |  | true |  | [public.stories](public.stories.md) |  |
| kind | varchar(10) |  | false |  |  |  |
| payload | jsonb |  | false |  |  |  |
| input_form | jsonb |  | false |  |  |  |
| image_copies | jsonb | '{}'::jsonb | false |  |  | 원본 업로드 키 → 서버 전용 불변 복사본 키. 재선점은 재사용, 재제출은 초기화 |
| status | varchar(10) |  | false |  |  |  |
| issues | jsonb | '[]'::jsonb | false |  |  |  |
| error_code | varchar(40) |  | true |  |  |  |
| attempt | integer | 1 | false |  |  | 초기 1, 선점·재제출마다 증가하는 늦은 결과 차단 토큰 |
| dispatched_at | timestamp with time zone |  | true |  |  | NULL은 미선점, 값은 임대 시작 시각. 임대 만료 뒤 재선점 가능 |
| created_at | timestamp with time zone | now() | false |  |  |  |
| updated_at | timestamp with time zone | now() | false |  |  |  |
| decided_at | timestamp with time zone |  | true |  |  |  |
| image_errors | jsonb | '[]'::jsonb | false |  |  | AI 이미지 실행 오류 목록(path, errorCode). 원본 입력 경로를 보존하고 조회 시 현재 폼으로 재매핑 |
| retry_count | integer | 0 | false |  |  | 일시 실패 자동 재시도 예약 횟수(최대 2). 사용자 재제출 시 0 |
| next_attempt_at | timestamp with time zone |  | true |  |  | 다음 자동 재시도 가능 시각. 선점 시 NULL |
| held_at | timestamp with time zone |  | true |  |  | 자동 재시도 소진 보류 시각. PENDING 유지, 폴러 선점 제외 |
| hold_reason | text |  | true |  |  | 보류 원인 코드. 사용자 응답에는 노출하지 않음 |
| request_platform | varchar(16) |  | true |  |  |  |
| request_country | varchar(2) |  | true |  |  |  |
| request_language | varchar(8) |  | true |  |  |  |
| request_app_version | varchar(50) |  | true |  |  |  |
| content_hash | character(64) |  | true |  |  | 공개 검수 접수 때 검수 대상 필드로 계산한 v1 SHA-256. 내용이 같은 반려 재사용 판정 |
| backfill | boolean | false | false |  |  | 일괄 검수 채우기 작업이 넣은 공개 검수 행. 선점은 거짓인 행을 먼저 |

## Constraints

| Name | Type | Definition |
| ---- | ---- | ---------- |
| ck_story_submissions_approved_target | CHECK | CHECK ((((status)::text <> 'APPROVED'::text) OR (story_id IS NOT NULL))) |
| ck_story_submissions_backfill | CHECK | CHECK (((NOT backfill) OR ((kind)::text = 'PUBLISH'::text))) |
| ck_story_submissions_content_hash | CHECK | CHECK (((content_hash IS NULL) OR ((kind)::text = 'PUBLISH'::text))) |
| ck_story_submissions_decision | CHECK | CHECK ((((status)::text = 'PENDING'::text) = (decided_at IS NULL))) |
| ck_story_submissions_error | CHECK | CHECK ((((status)::text = 'FAILED'::text) = (error_code IS NOT NULL))) |
| ck_story_submissions_hold | CHECK | CHECK ((((held_at IS NULL) AND (hold_reason IS NULL)) OR ((held_at IS NOT NULL) AND (hold_reason IS NOT NULL) AND ((status)::text = 'PENDING'::text) AND (next_attempt_at IS NULL)))) |
| ck_story_submissions_json | CHECK | CHECK (((jsonb_typeof(payload) = 'object'::text) AND (jsonb_typeof(issues) = 'array'::text))) |
| ck_story_submissions_owner | CHECK | CHECK ((((kind)::text = 'PUBLISH'::text) OR (user_id IS NOT NULL))) |
| ck_story_submissions_target | CHECK | CHECK ((((kind)::text = 'CREATE'::text) OR (story_id IS NOT NULL))) |
| story_submissions_attempt_check | CHECK | CHECK ((attempt > 0)) |
| story_submissions_image_copies_check | CHECK | CHECK ((jsonb_typeof(image_copies) = 'object'::text)) |
| story_submissions_image_errors_check | CHECK | CHECK ((jsonb_typeof(image_errors) = 'array'::text)) |
| story_submissions_kind_check | CHECK | CHECK (((kind)::text = ANY ((ARRAY['CREATE'::character varying, 'UPDATE'::character varying, 'PUBLISH'::character varying])::text[]))) |
| story_submissions_retry_count_check | CHECK | CHECK (((retry_count >= 0) AND (retry_count <= 2))) |
| story_submissions_status_check | CHECK | CHECK (((status)::text = ANY ((ARRAY['PENDING'::character varying, 'APPROVED'::character varying, 'REJECTED'::character varying, 'FAILED'::character varying])::text[]))) |
| story_submissions_story_id_fkey | FOREIGN KEY | FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE |
| story_submissions_user_id_fkey | FOREIGN KEY | FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE |
| story_submissions_pkey | PRIMARY KEY | PRIMARY KEY (id) |
| story_submissions_public_id_key | UNIQUE | UNIQUE (public_id) |

## Indexes

| Name | Definition |
| ---- | ---------- |
| story_submissions_pkey | CREATE UNIQUE INDEX story_submissions_pkey ON public.story_submissions USING btree (id) |
| story_submissions_public_id_key | CREATE UNIQUE INDEX story_submissions_public_id_key ON public.story_submissions USING btree (public_id) |
| uq_story_submissions_pending | CREATE UNIQUE INDEX uq_story_submissions_pending ON public.story_submissions USING btree (story_id) WHERE ((story_id IS NOT NULL) AND ((status)::text = 'PENDING'::text)) |
| uq_story_submissions_unapproved | CREATE UNIQUE INDEX uq_story_submissions_unapproved ON public.story_submissions USING btree (story_id) WHERE ((story_id IS NOT NULL) AND ((status)::text <> 'APPROVED'::text)) |
| ix_story_submissions_owner | CREATE INDEX ix_story_submissions_owner ON public.story_submissions USING btree (user_id, created_at DESC, id DESC) |
| ix_story_submissions_claim | CREATE INDEX ix_story_submissions_claim ON public.story_submissions USING btree (backfill, id, next_attempt_at, dispatched_at) WHERE (((status)::text = 'PENDING'::text) AND (held_at IS NULL)) |

## Relations

```mermaid
erDiagram

"public.story_submissions" }o--o| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.story_submissions" }o--o| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"

"public.story_submissions" {
  bigint id
  uuid public_id
  bigint user_id FK
  bigint story_id FK
  varchar_10_ kind
  jsonb payload
  jsonb input_form
  jsonb image_copies
  varchar_10_ status
  jsonb issues
  varchar_40_ error_code
  integer attempt
  timestamp_with_time_zone dispatched_at
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
  timestamp_with_time_zone decided_at
  jsonb image_errors
  integer retry_count
  timestamp_with_time_zone next_attempt_at
  timestamp_with_time_zone held_at
  text hold_reason
  varchar_16_ request_platform
  varchar_2_ request_country
  varchar_8_ request_language
  varchar_50_ request_app_version
  character_64_ content_hash
  boolean backfill
}
"public.users" {
  bigint id
  uuid public_id
  varchar_50_ nickname
  text profile_image_url
  text profile_thumbnail_base64
  varchar_20_ status
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
  timestamp_with_time_zone deleted_at
  varchar_16_ invite_code
  bigint inviter_user_id FK
  timestamp_with_time_zone migrated_at
  integer migration_attempts
  timestamp_with_time_zone member_trial_seeded_at
  timestamp_with_time_zone rejoined_at
  bigint reward_identity_user_id
  varchar_20_ withdrawn_from_status
  boolean service_push_enabled
  timestamp_with_time_zone marketing_push_agreed_at
  timestamp_with_time_zone marketing_push_night_agreed_at
}
"public.stories" {
  bigint id
  bigint user_id
  varchar_100_ title
  varchar_255_ one_line_intro
  text description
  varchar_700_ genre
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
  timestamp_with_time_zone deleted_at
  uuid public_id
  varchar_20_ status
  varchar_20_ visibility
  varchar_64_ thumbnail_image_key FK
  text thumbnail_image_url
  varchar_20_ thumbnail_moderation_status
  text protagonist_name
  timestamp_with_time_zone taken_down_at
  varchar_30_ takedown_reason
  varchar_100_ takedown_reason_detail
  varchar_20_ publish_review_status
}
```

---

> Generated by [tbls](https://github.com/k1LoW/tbls)
