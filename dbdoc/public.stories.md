# public.stories

## Columns

| Name | Type | Default | Nullable | Children | Parents | Comment |
| ---- | ---- | ------- | -------- | -------- | ------- | ------- |
| id | bigint | nextval('stories_id_seq'::regclass) | false | [public.story_settings](public.story_settings.md) [public.story_start_settings](public.story_start_settings.md) [public.story_chats](public.story_chats.md) [public.story_lorebooks](public.story_lorebooks.md) [public.story_main_events](public.story_main_events.md) [public.user_story_ending_reaches](public.user_story_ending_reaches.md) [public.story_characters](public.story_characters.md) [public.story_likes](public.story_likes.md) [public.story_reports](public.story_reports.md) [public.story_public_snapshots](public.story_public_snapshots.md) [public.push_campaigns](public.push_campaigns.md) [public.story_submissions](public.story_submissions.md) [public.home_section_stories](public.home_section_stories.md) [public.user_blocks](public.user_blocks.md) |  |  |
| user_id | bigint |  | true |  |  |  |
| title | varchar(100) |  | false |  |  |  |
| one_line_intro | varchar(255) |  | true |  |  |  |
| description | text |  | true |  |  |  |
| genre | varchar(700) |  | true |  |  |  |
| created_at | timestamp with time zone | now() | false |  |  |  |
| updated_at | timestamp with time zone | now() | false |  |  |  |
| deleted_at | timestamp with time zone |  | true |  |  |  |
| public_id | uuid | gen_random_uuid() | false |  |  |  |
| status | varchar(20) | 'PUBLISHED'::character varying | false |  |  |  |
| visibility | varchar(20) | 'PUBLIC'::character varying | false |  |  |  |
| thumbnail_image_key | varchar(64) |  | true |  | [public.image_presets](public.image_presets.md) |  |
| thumbnail_image_url | text |  | true |  |  |  |
| thumbnail_moderation_status | varchar(20) | 'APPROVED'::character varying | false |  |  |  |
| protagonist_name | text |  | true |  |  |  |
| taken_down_at | timestamp with time zone |  | true |  |  |  |
| takedown_reason | varchar(30) |  | true |  |  |  |
| takedown_reason_detail | varchar(100) |  | true |  |  |  |
| publish_review_status | varchar(20) |  | true |  |  | 간편 제작 공개 검수 표시(PENDING, REQUIRED, REJECTED). 값이 있으면 다른 사용자에게 공개되지 않음 |

## Constraints

| Name | Type | Definition |
| ---- | ---- | ---------- |
| ck_stories_protagonist_name_length | CHECK | CHECK (((protagonist_name IS NULL) OR ((char_length(protagonist_name) >= 1) AND (char_length(protagonist_name) <= 30)))) |
| ck_stories_publish_review_private | CHECK | CHECK (((publish_review_status IS NULL) OR ((publish_review_status)::text = 'PENDING'::text) OR ((visibility)::text = 'PRIVATE'::text))) |
| ck_stories_publish_review_status | CHECK | CHECK (((publish_review_status)::text = ANY ((ARRAY['PENDING'::character varying, 'REQUIRED'::character varying, 'REJECTED'::character varying])::text[]))) |
| ck_stories_status | CHECK | CHECK (((status)::text = ANY ((ARRAY['DRAFT'::character varying, 'PUBLISHED'::character varying])::text[]))) |
| ck_stories_thumbnail_moderation | CHECK | CHECK (((thumbnail_moderation_status)::text = ANY ((ARRAY['APPROVED'::character varying, 'PENDING'::character varying, 'REJECTED'::character varying])::text[]))) |
| ck_stories_visibility | CHECK | CHECK (((visibility)::text = ANY ((ARRAY['PUBLIC'::character varying, 'PRIVATE'::character varying])::text[]))) |
| stories_takedown_detail_check | CHECK | CHECK ((((NOT ((takedown_reason)::text IS DISTINCT FROM 'ETC'::text)) AND (takedown_reason_detail IS NOT NULL) AND (length(TRIM(BOTH FROM takedown_reason_detail)) > 0)) OR (((takedown_reason)::text IS DISTINCT FROM 'ETC'::text) AND (takedown_reason_detail IS NULL)))) |
| stories_takedown_reason_check | CHECK | CHECK (((takedown_reason)::text = ANY ((ARRAY['SEXUAL_CONTENT'::character varying, 'COPYRIGHT_INFRINGEMENT'::character varying, 'HATE_SPEECH'::character varying, 'ETC'::character varying])::text[]))) |
| stories_takedown_state_check | CHECK | CHECK ((((taken_down_at IS NULL) AND (takedown_reason IS NULL)) OR ((taken_down_at IS NOT NULL) AND (takedown_reason IS NOT NULL) AND ((visibility)::text = 'PRIVATE'::text)))) |
| stories_pkey | PRIMARY KEY | PRIMARY KEY (id) |
| uq_stories_public_id | UNIQUE | UNIQUE (public_id) |
| fk_stories_thumbnail_image_key | FOREIGN KEY | FOREIGN KEY (thumbnail_image_key) REFERENCES image_presets(image_key) |

## Indexes

| Name | Definition |
| ---- | ---------- |
| stories_pkey | CREATE UNIQUE INDEX stories_pkey ON public.stories USING btree (id) |
| uq_stories_public_id | CREATE UNIQUE INDEX uq_stories_public_id ON public.stories USING btree (public_id) |
| idx_stories_user_created | CREATE INDEX idx_stories_user_created ON public.stories USING btree (user_id, created_at DESC, id DESC) WHERE (deleted_at IS NULL) |
| idx_stories_admin_created_public | CREATE INDEX idx_stories_admin_created_public ON public.stories USING btree (created_at DESC, public_id) |
| idx_stories_admin_owner_created | CREATE INDEX idx_stories_admin_owner_created ON public.stories USING btree (user_id, created_at DESC) |

## Relations

```mermaid
erDiagram

"public.story_settings" |o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_start_settings" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_chats" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_lorebooks" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_main_events" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.user_story_ending_reaches" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_characters" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_likes" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_reports" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_public_snapshots" |o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.push_campaigns" }o--o| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id)"
"public.story_submissions" }o--o| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.home_section_stories" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.user_blocks" }o--o| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE SET NULL"
"public.stories" }o--o| "public.image_presets" : "FOREIGN KEY (thumbnail_image_key) REFERENCES image_presets(image_key)"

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
"public.story_settings" {
  bigint id
  bigint story_id FK
  text world_setting
  text character_setting
  text user_role_setting
  text rule_setting
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
}
"public.story_start_settings" {
  bigint id
  bigint story_id FK
  varchar_100_ name
  text prologue
  text start_situation
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
  uuid public_id
}
"public.story_chats" {
  bigint id
  bigint user_id
  bigint story_id FK
  bigint start_setting_id FK
  varchar_100_ title
  text summary
  integer current_turn
  varchar_20_ status
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
  timestamp_with_time_zone deleted_at
  uuid public_id
  integer regenerated_count
  bigint target_main_event_id FK
  integer target_progress_turns
  bigint reached_ending_id FK
  uuid creation_id
  text story_prologue_snapshot
  varchar_100_ reached_ending_name_snapshot
  jsonb occurred_main_event_names_snapshot
  text persona_name_snapshot
  text persona_description_snapshot
  varchar_20_ model_code FK
  boolean long_response
  integer summary_through_turn
  integer revision
  integer hidden_turn_count
  bigint forked_from_chat_id FK
  integer forked_from_turn
}
"public.story_lorebooks" {
  bigint id
  bigint story_id FK
  bigint lorebook_id FK
  smallint sort_order
  timestamp_with_time_zone created_at
}
"public.story_main_events" {
  bigint id
  bigint story_id FK
  varchar_100_ name
  text description
  text key_sentence
  smallint sort_order
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
}
"public.user_story_ending_reaches" {
  bigint id
  bigint user_id FK
  bigint story_id FK
  bigint ending_id FK
  timestamp_with_time_zone created_at
  varchar_100_ ending_name_snapshot
}
"public.story_characters" {
  bigint id
  uuid public_id
  bigint story_id FK
  varchar_100_ name
  text image_url
  text gender
  text age
  text body
  text face
  text hair
  text outfit
  text visual_identity
  timestamp_with_time_zone created_at
  text description
}
"public.story_likes" {
  bigint id
  bigint user_id FK
  bigint story_id FK
  timestamp_with_time_zone created_at
}
"public.story_reports" {
  bigint id
  bigint user_id FK
  bigint story_id FK
  varchar_20_ reason
  text detail
  timestamp_with_time_zone created_at
  timestamp_with_time_zone resolved_at
  varchar_20_ resolution
  bigint resolved_by_user_id FK
}
"public.story_public_snapshots" {
  bigint story_id FK
  jsonb snapshot
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
}
"public.push_campaigns" {
  bigint id
  uuid public_id
  varchar_100_ title
  varchar_300_ body
  timestamp_with_time_zone scheduled_at
  varchar_20_ status
  integer target_count
  integer sent_count
  integer skipped_count
  timestamp_with_time_zone started_at
  timestamp_with_time_zone finished_at
  timestamp_with_time_zone created_at
  varchar_16_ kind
  bigint notice_id FK
  bigint story_id FK
  varchar_16_ notice_tag
  boolean deep_link_included
  varchar_40_ failure_reason
}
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
"public.home_section_stories" {
  bigint section_id FK
  bigint story_id FK
  integer sort_order
}
"public.user_blocks" {
  bigint id
  uuid public_id
  bigint blocker_user_id FK
  bigint blocked_user_id FK
  bigint story_id FK
  timestamp_with_time_zone created_at
}
"public.image_presets" {
  bigint id
  varchar_64_ image_key
  varchar_20_ type
  varchar_50_ mood
  varchar_50_ subject
  varchar_50_ prop
  timestamp_with_time_zone deactivated_at
  timestamp_with_time_zone created_at
}
```

---

> Generated by [tbls](https://github.com/k1LoW/tbls)
