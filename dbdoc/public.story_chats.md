# public.story_chats

## Columns

| Name | Type | Default | Nullable | Children | Parents | Comment |
| ---- | ---- | ------- | -------- | -------- | ------- | ------- |
| id | bigint | nextval('story_chats_id_seq'::regclass) | false | [public.story_chats](public.story_chats.md) [public.story_messages](public.story_messages.md) [public.story_choices](public.story_choices.md) [public.story_chat_main_events](public.story_chat_main_events.md) [public.story_chat_shares](public.story_chat_shares.md) [public.story_chat_summaries](public.story_chat_summaries.md) |  |  |
| user_id | bigint |  | true |  |  |  |
| story_id | bigint |  | false |  | [public.stories](public.stories.md) |  |
| start_setting_id | bigint |  | true |  | [public.story_start_settings](public.story_start_settings.md) |  |
| title | varchar(100) |  | true |  |  |  |
| summary | text |  | true |  |  |  |
| current_turn | integer | 0 | false |  |  |  |
| status | varchar(20) | 'ACTIVE'::character varying | false |  |  |  |
| created_at | timestamp with time zone | now() | false |  |  |  |
| updated_at | timestamp with time zone | now() | false |  |  |  |
| deleted_at | timestamp with time zone |  | true |  |  |  |
| public_id | uuid | gen_random_uuid() | false |  |  |  |
| regenerated_count | integer | 0 | false |  |  |  |
| target_main_event_id | bigint |  | true |  | [public.story_main_events](public.story_main_events.md) |  |
| target_progress_turns | integer | 0 | false |  |  |  |
| reached_ending_id | bigint |  | true |  | [public.story_endings](public.story_endings.md) |  |
| creation_id | uuid |  | true |  |  | KNK-751: 이 채팅이 시작한 스토리의 간편 제작 creation_id(story_creation_sessions.storyline_request_id). 일반 제작 스토리는 NULL. |
| story_prologue_snapshot | text |  | true |  |  |  |
| reached_ending_name_snapshot | varchar(100) |  | true |  |  |  |
| occurred_main_event_names_snapshot | jsonb |  | true |  |  |  |
| persona_name_snapshot | text |  | true |  |  |  |
| persona_description_snapshot | text |  | true |  |  |  |
| model_code | varchar(20) | 'LITE'::character varying | false |  | [public.chat_models](public.chat_models.md) |  |
| long_response | boolean | false | false |  |  |  |
| summary_through_turn | integer | 0 | false |  |  |  |
| revision | integer | 0 | false |  |  |  |
| hidden_turn_count | integer | 0 | false |  |  |  |
| forked_from_chat_id | bigint |  | true |  | [public.story_chats](public.story_chats.md) |  |
| forked_from_turn | integer | 0 | false |  |  |  |

## Constraints

| Name | Type | Definition |
| ---- | ---- | ---------- |
| ck_story_chats_current_turn | CHECK | CHECK ((current_turn >= 0)) |
| ck_story_chats_forked_from_turn | CHECK | CHECK ((forked_from_turn >= 0)) |
| ck_story_chats_persona_description_length | CHECK | CHECK (((persona_description_snapshot IS NULL) OR ((char_length(persona_description_snapshot) >= 1) AND (char_length(persona_description_snapshot) <= 1000)))) |
| ck_story_chats_persona_name_length | CHECK | CHECK (((persona_name_snapshot IS NULL) OR ((char_length(persona_name_snapshot) >= 1) AND (char_length(persona_name_snapshot) <= 20)))) |
| ck_story_chats_persona_pair | CHECK | CHECK (((persona_name_snapshot IS NULL) = (persona_description_snapshot IS NULL))) |
| ck_story_chats_regenerated_count | CHECK | CHECK ((regenerated_count >= 0)) |
| ck_story_chats_status | CHECK | CHECK (((status)::text = ANY ((ARRAY['ACTIVE'::character varying, 'ENDED'::character varying])::text[]))) |
| ck_story_chats_summary_through_turn | CHECK | CHECK ((summary_through_turn >= 0)) |
| story_chats_hidden_turn_count_check | CHECK | CHECK ((hidden_turn_count >= 0)) |
| story_chats_revision_check | CHECK | CHECK ((revision >= 0)) |
| story_chats_story_id_fkey | FOREIGN KEY | FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE |
| story_chats_start_setting_id_fkey | FOREIGN KEY | FOREIGN KEY (start_setting_id) REFERENCES story_start_settings(id) ON DELETE SET NULL |
| fk_story_chats_forked_from_chat | FOREIGN KEY | FOREIGN KEY (forked_from_chat_id) REFERENCES story_chats(id) |
| story_chats_pkey | PRIMARY KEY | PRIMARY KEY (id) |
| uq_story_chats_public_id | UNIQUE | UNIQUE (public_id) |
| fk_story_chats_reached_ending | FOREIGN KEY | FOREIGN KEY (reached_ending_id) REFERENCES story_endings(id) ON DELETE SET NULL |
| fk_story_chats_target_main_event | FOREIGN KEY | FOREIGN KEY (target_main_event_id) REFERENCES story_main_events(id) ON DELETE SET NULL |
| story_chats_model_code_fkey | FOREIGN KEY | FOREIGN KEY (model_code) REFERENCES chat_models(code) |

## Indexes

| Name | Definition |
| ---- | ---------- |
| story_chats_pkey | CREATE UNIQUE INDEX story_chats_pkey ON public.story_chats USING btree (id) |
| uq_story_chats_public_id | CREATE UNIQUE INDEX uq_story_chats_public_id ON public.story_chats USING btree (public_id) |
| idx_story_chats_user_updated | CREATE INDEX idx_story_chats_user_updated ON public.story_chats USING btree (user_id, updated_at DESC, id DESC) WHERE (deleted_at IS NULL) |
| idx_story_chats_admin_created_public | CREATE INDEX idx_story_chats_admin_created_public ON public.story_chats USING btree (created_at DESC, public_id) |
| idx_story_chats_admin_story_created | CREATE INDEX idx_story_chats_admin_story_created ON public.story_chats USING btree (story_id, created_at DESC, public_id) INCLUDE (current_turn) WHERE (deleted_at IS NULL) |
| idx_story_chats_user_created | CREATE INDEX idx_story_chats_user_created ON public.story_chats USING btree (user_id, created_at) |
| idx_story_chats_story_turns | CREATE INDEX idx_story_chats_story_turns ON public.story_chats USING btree (story_id) INCLUDE (current_turn, hidden_turn_count, regenerated_count, forked_from_turn) |

## Relations

```mermaid
erDiagram

"public.story_chats" }o--o| "public.story_chats" : "FOREIGN KEY (forked_from_chat_id) REFERENCES story_chats(id)"
"public.story_messages" }o--|| "public.story_chats" : "FOREIGN KEY (chat_id) REFERENCES story_chats(id) ON DELETE CASCADE"
"public.story_choices" }o--|| "public.story_chats" : "FOREIGN KEY (chat_id) REFERENCES story_chats(id) ON DELETE CASCADE"
"public.story_chat_main_events" }o--|| "public.story_chats" : "FOREIGN KEY (chat_id) REFERENCES story_chats(id) ON DELETE CASCADE"
"public.story_chat_shares" }o--|| "public.story_chats" : "FOREIGN KEY (chat_id) REFERENCES story_chats(id) ON DELETE CASCADE"
"public.story_chat_summaries" }o--|| "public.story_chats" : "FOREIGN KEY (chat_id) REFERENCES story_chats(id)"
"public.story_chats" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_chats" }o--o| "public.story_start_settings" : "FOREIGN KEY (start_setting_id) REFERENCES story_start_settings(id) ON DELETE SET NULL"
"public.story_chats" }o--o| "public.story_main_events" : "FOREIGN KEY (target_main_event_id) REFERENCES story_main_events(id) ON DELETE SET NULL"
"public.story_chats" }o--o| "public.story_endings" : "FOREIGN KEY (reached_ending_id) REFERENCES story_endings(id) ON DELETE SET NULL"
"public.story_chats" }o--|| "public.chat_models" : "FOREIGN KEY (model_code) REFERENCES chat_models(code)"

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
"public.story_messages" {
  bigint id
  bigint chat_id FK
  varchar_16_ role
  text content
  integer message_order
  timestamp_with_time_zone created_at
  bigint reached_ending_id FK
  varchar_100_ reached_ending_name_snapshot
  bigint credit_transaction_id FK
  varchar_20_ model_code FK
  timestamp_with_time_zone hidden_at
  varchar_20_ turn_kind
}
"public.story_choices" {
  bigint id
  bigint chat_id FK
  bigint message_id FK
  text choice_text
  smallint choice_order
  boolean is_selected
  timestamp_with_time_zone selected_at
  timestamp_with_time_zone created_at
  boolean is_edited
}
"public.story_chat_main_events" {
  bigint id
  bigint chat_id FK
  bigint main_event_id FK
  timestamp_with_time_zone created_at
}
"public.story_chat_shares" {
  bigint id
  uuid public_id
  bigint chat_id FK
  integer turn_cutoff
  timestamp_with_time_zone created_at
  varchar_16_ review_status
  character_64_ reviewed_hash
  integer review_attempt
  integer review_retry_count
  timestamp_with_time_zone review_next_attempt_at
  timestamp_with_time_zone review_dispatched_at
  timestamp_with_time_zone review_held_at
  varchar_40_ review_error_code
  jsonb review_rules
  timestamp_with_time_zone reviewed_at
}
"public.story_chat_summaries" {
  bigint id
  bigint chat_id FK
  integer through_turn
  text summary
  timestamp_with_time_zone invalidated_at
  timestamp_with_time_zone created_at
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
"public.story_endings" {
  bigint id
  varchar_100_ title
  text content
  text condition_text
  smallint sort_order
  boolean enabled
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
  bigint start_setting_id FK
  varchar_100_ name
  integer min_turns
  text achievement_condition
  text epilogue
}
"public.chat_models" {
  varchar_20_ code
  varchar_30_ name
  bigint turn_cost
  integer sort_order
  boolean is_active
  boolean is_default
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
  bigint promo_turn_cost
  timestamp_with_time_zone promo_starts_at
  timestamp_with_time_zone promo_ends_at
}
```

---

> Generated by [tbls](https://github.com/k1LoW/tbls)
