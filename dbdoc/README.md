# manyak

## Tables

| Name | Columns | Comment | Type |
| ---- | ------- | ------- | ---- |
| [public.story_creation_tags](public.story_creation_tags.md) | 10 |  | BASE TABLE |
| [public.story_creation_sessions](public.story_creation_sessions.md) | 9 |  | BASE TABLE |
| [public.story_creation_session_tags](public.story_creation_session_tags.md) | 5 |  | BASE TABLE |
| [public.story_creation_storylines](public.story_creation_storylines.md) | 6 |  | BASE TABLE |
| [public.story_creation_storyline_recommended_infos](public.story_creation_storyline_recommended_infos.md) | 5 |  | BASE TABLE |
| [public.stories](public.stories.md) | 20 |  | BASE TABLE |
| [public.story_settings](public.story_settings.md) | 8 |  | BASE TABLE |
| [public.story_start_settings](public.story_start_settings.md) | 8 |  | BASE TABLE |
| [public.story_suggested_inputs](public.story_suggested_inputs.md) | 5 |  | BASE TABLE |
| [public.story_chats](public.story_chats.md) | 29 |  | BASE TABLE |
| [public.story_messages](public.story_messages.md) | 12 |  | BASE TABLE |
| [public.story_choices](public.story_choices.md) | 9 |  | BASE TABLE |
| [public.story_creation_storyline_ratings](public.story_creation_storyline_ratings.md) | 5 |  | BASE TABLE |
| [public.feedbacks](public.feedbacks.md) | 8 |  | BASE TABLE |
| [public.ai_call_logs](public.ai_call_logs.md) | 22 |  | BASE TABLE |
| [public.users](public.users.md) | 20 |  | BASE TABLE |
| [public.social_accounts](public.social_accounts.md) | 11 |  | BASE TABLE |
| [public.lorebooks](public.lorebooks.md) | 8 |  | BASE TABLE |
| [public.story_lorebooks](public.story_lorebooks.md) | 5 |  | BASE TABLE |
| [public.story_endings](public.story_endings.md) | 13 |  | BASE TABLE |
| [public.credit_wallets](public.credit_wallets.md) | 5 |  | BASE TABLE |
| [public.credit_transactions](public.credit_transactions.md) | 8 |  | BASE TABLE |
| [public.story_main_events](public.story_main_events.md) | 8 |  | BASE TABLE |
| [public.story_message_versions](public.story_message_versions.md) | 7 |  | BASE TABLE |
| [public.credit_lots](public.credit_lots.md) | 7 |  | BASE TABLE |
| [public.story_chat_main_events](public.story_chat_main_events.md) | 4 |  | BASE TABLE |
| [public.user_story_ending_reaches](public.user_story_ending_reaches.md) | 6 |  | BASE TABLE |
| [public.image_presets](public.image_presets.md) | 8 |  | BASE TABLE |
| [public.image_preset_genres](public.image_preset_genres.md) | 2 |  | BASE TABLE |
| [public.story_creation_requests](public.story_creation_requests.md) | 12 |  | BASE TABLE |
| [public.story_chat_shares](public.story_chat_shares.md) | 15 |  | BASE TABLE |
| [public.story_creation_characters](public.story_creation_characters.md) | 7 |  | BASE TABLE |
| [public.story_characters](public.story_characters.md) | 14 |  | BASE TABLE |
| [public.story_likes](public.story_likes.md) | 4 |  | BASE TABLE |
| [public.story_reports](public.story_reports.md) | 9 |  | BASE TABLE |
| [public.credit_policies](public.credit_policies.md) | 4 |  | BASE TABLE |
| [public.story_public_snapshots](public.story_public_snapshots.md) | 4 | KNK-1065: 스토리가 마지막으로 공개(PUBLISHED AND PUBLIC)였던 시점의 표시·생성 재료. 읽을 수 없는 스토리를 참조하는 채팅 경로가 현재 값 대신 읽는다. | BASE TABLE |
| [public.device_push_tokens](public.device_push_tokens.md) | 6 |  | BASE TABLE |
| [public.push_message_templates](public.push_message_templates.md) | 7 |  | BASE TABLE |
| [public.story_character_images](public.story_character_images.md) | 8 |  | BASE TABLE |
| [public.push_campaigns](public.push_campaigns.md) | 18 |  | BASE TABLE |
| [public.credit_orders](public.credit_orders.md) | 21 |  | BASE TABLE |
| [public.groble_refund_marks](public.groble_refund_marks.md) | 3 |  | BASE TABLE |
| [public.user_consents](public.user_consents.md) | 4 |  | BASE TABLE |
| [public.guest_consents](public.guest_consents.md) | 4 |  | BASE TABLE |
| [public.push_outbox](public.push_outbox.md) | 10 |  | BASE TABLE |
| [public.story_submissions](public.story_submissions.md) | 27 | 일반 제작 등록·수정 검수 제출본. 승인 전 라이브와 분리 | BASE TABLE |
| [public.story_creation_tag_aliases](public.story_creation_tag_aliases.md) | 4 |  | BASE TABLE |
| [public.user_personas](public.user_personas.md) | 8 |  | BASE TABLE |
| [public.art_styles](public.art_styles.md) | 8 |  | BASE TABLE |
| [public.story_drafts](public.story_drafts.md) | 13 |  | BASE TABLE |
| [public.admin_accounts](public.admin_accounts.md) | 2 | 관리자 역할. 운영자가 직접 부여·회수한다 | BASE TABLE |
| [public.admin_audit_logs](public.admin_audit_logs.md) | 12 | 관리자 변경·개인정보 접속 기록. 영구 보존 | BASE TABLE |
| [public.credit_admin_adjustments](public.credit_admin_adjustments.md) | 13 |  | BASE TABLE |
| [public.push_delivery_results](public.push_delivery_results.md) | 11 |  | BASE TABLE |
| [public.notices](public.notices.md) | 13 | 공지 초안과 게시. 알림 요청한 공지는 삭제하지 않는다 | BASE TABLE |
| [public.chat_models](public.chat_models.md) | 11 |  | BASE TABLE |
| [public.admin_analytics_daily_values](public.admin_analytics_daily_values.md) | 8 |  | BASE TABLE |
| [public.admin_analytics_range_values](public.admin_analytics_range_values.md) | 9 |  | BASE TABLE |
| [public.user_notifications](public.user_notifications.md) | 14 |  | BASE TABLE |
| [public.story_chat_summaries](public.story_chat_summaries.md) | 6 |  | BASE TABLE |
| [public.home_sections](public.home_sections.md) | 11 |  | BASE TABLE |
| [public.home_section_genres](public.home_section_genres.md) | 2 |  | BASE TABLE |
| [public.home_section_stories](public.home_section_stories.md) | 3 |  | BASE TABLE |
| [public.user_blocks](public.user_blocks.md) | 6 |  | BASE TABLE |
| [public.story_submissions_publish_archive](public.story_submissions_publish_archive.md) | 27 | 이전 이미지 롤백 동안 승인된 공개 검수 행의 임시 보관. 평소 비어 있음 | BASE TABLE |

## Relations

```mermaid
erDiagram

"public.story_creation_sessions" }o--o| "public.ai_call_logs" : "FOREIGN KEY (storyline_ai_call_log_id) REFERENCES ai_call_logs(id) ON DELETE SET NULL"
"public.story_creation_session_tags" }o--|| "public.story_creation_tags" : "FOREIGN KEY (tag_id) REFERENCES story_creation_tags(id)"
"public.story_creation_session_tags" }o--|| "public.story_creation_sessions" : "FOREIGN KEY (creation_session_id) REFERENCES story_creation_sessions(id) ON DELETE CASCADE"
"public.story_creation_session_tags" }o--o| "public.story_creation_characters" : "FOREIGN KEY (character_id) REFERENCES story_creation_characters(id) ON DELETE CASCADE"
"public.story_creation_storylines" }o--|| "public.story_creation_sessions" : "FOREIGN KEY (creation_session_id) REFERENCES story_creation_sessions(id) ON DELETE CASCADE"
"public.story_creation_storyline_recommended_infos" }o--|| "public.story_creation_storylines" : "FOREIGN KEY (storyline_id) REFERENCES story_creation_storylines(id) ON DELETE CASCADE"
"public.stories" }o--o| "public.image_presets" : "FOREIGN KEY (thumbnail_image_key) REFERENCES image_presets(image_key)"
"public.story_settings" |o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_start_settings" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_suggested_inputs" }o--|| "public.story_start_settings" : "FOREIGN KEY (start_setting_id) REFERENCES story_start_settings(id) ON DELETE CASCADE"
"public.story_chats" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_chats" }o--o| "public.story_start_settings" : "FOREIGN KEY (start_setting_id) REFERENCES story_start_settings(id) ON DELETE SET NULL"
"public.story_chats" }o--o| "public.story_chats" : "FOREIGN KEY (forked_from_chat_id) REFERENCES story_chats(id)"
"public.story_chats" }o--o| "public.story_endings" : "FOREIGN KEY (reached_ending_id) REFERENCES story_endings(id) ON DELETE SET NULL"
"public.story_chats" }o--o| "public.story_main_events" : "FOREIGN KEY (target_main_event_id) REFERENCES story_main_events(id) ON DELETE SET NULL"
"public.story_chats" }o--|| "public.chat_models" : "FOREIGN KEY (model_code) REFERENCES chat_models(code)"
"public.story_messages" }o--|| "public.story_chats" : "FOREIGN KEY (chat_id) REFERENCES story_chats(id) ON DELETE CASCADE"
"public.story_messages" }o--o| "public.story_endings" : "FOREIGN KEY (reached_ending_id) REFERENCES story_endings(id) ON DELETE SET NULL"
"public.story_messages" }o--o| "public.credit_transactions" : "FOREIGN KEY (credit_transaction_id) REFERENCES credit_transactions(id)"
"public.story_messages" }o--o| "public.chat_models" : "FOREIGN KEY (model_code) REFERENCES chat_models(code)"
"public.story_choices" }o--|| "public.story_chats" : "FOREIGN KEY (chat_id) REFERENCES story_chats(id) ON DELETE CASCADE"
"public.story_choices" }o--|| "public.story_messages" : "FOREIGN KEY (message_id) REFERENCES story_messages(id) ON DELETE CASCADE"
"public.story_creation_storyline_ratings" |o--|| "public.story_creation_storylines" : "FOREIGN KEY (storyline_id) REFERENCES story_creation_storylines(id) ON DELETE CASCADE"
"public.users" }o--o| "public.users" : "FOREIGN KEY (inviter_user_id) REFERENCES users(id) ON DELETE SET NULL"
"public.social_accounts" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.story_lorebooks" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_lorebooks" }o--|| "public.lorebooks" : "FOREIGN KEY (lorebook_id) REFERENCES lorebooks(id) ON DELETE CASCADE"
"public.story_endings" }o--|| "public.story_start_settings" : "FOREIGN KEY (start_setting_id) REFERENCES story_start_settings(id) ON DELETE CASCADE"
"public.credit_wallets" |o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.credit_transactions" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.story_main_events" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_message_versions" }o--|| "public.story_messages" : "FOREIGN KEY (message_id) REFERENCES story_messages(id) ON DELETE CASCADE"
"public.story_message_versions" }o--o| "public.credit_transactions" : "FOREIGN KEY (credit_transaction_id) REFERENCES credit_transactions(id)"
"public.credit_lots" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.credit_lots" }o--o| "public.credit_transactions" : "FOREIGN KEY (transaction_id) REFERENCES credit_transactions(id)"
"public.story_chat_main_events" }o--|| "public.story_chats" : "FOREIGN KEY (chat_id) REFERENCES story_chats(id) ON DELETE CASCADE"
"public.story_chat_main_events" }o--|| "public.story_main_events" : "FOREIGN KEY (main_event_id) REFERENCES story_main_events(id) ON DELETE CASCADE"
"public.user_story_ending_reaches" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.user_story_ending_reaches" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.user_story_ending_reaches" }o--o| "public.story_endings" : "FOREIGN KEY (ending_id) REFERENCES story_endings(id) ON DELETE SET NULL"
"public.image_preset_genres" }o--|| "public.story_creation_tags" : "FOREIGN KEY (tag_id) REFERENCES story_creation_tags(id)"
"public.image_preset_genres" }o--|| "public.image_presets" : "FOREIGN KEY (image_preset_id) REFERENCES image_presets(id) ON DELETE CASCADE"
"public.story_chat_shares" }o--|| "public.story_chats" : "FOREIGN KEY (chat_id) REFERENCES story_chats(id) ON DELETE CASCADE"
"public.story_creation_characters" }o--|| "public.story_creation_sessions" : "FOREIGN KEY (creation_session_id) REFERENCES story_creation_sessions(id) ON DELETE CASCADE"
"public.story_characters" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_likes" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_likes" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.story_reports" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_reports" }o--o| "public.users" : "FOREIGN KEY (resolved_by_user_id) REFERENCES users(id)"
"public.story_reports" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.story_public_snapshots" |o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.device_push_tokens" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.story_character_images" }o--|| "public.story_characters" : "FOREIGN KEY (character_id) REFERENCES story_characters(id) ON DELETE CASCADE"
"public.push_campaigns" }o--o| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id)"
"public.push_campaigns" }o--o| "public.notices" : "FOREIGN KEY (notice_id) REFERENCES notices(id)"
"public.credit_orders" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id)"
"public.credit_orders" }o--o| "public.credit_transactions" : "FOREIGN KEY (credit_transaction_id) REFERENCES credit_transactions(id)"
"public.user_consents" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id)"
"public.story_submissions" }o--o| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.story_submissions" }o--o| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.story_creation_tag_aliases" }o--|| "public.story_creation_tags" : "FOREIGN KEY (tag_id) REFERENCES story_creation_tags(id)"
"public.user_personas" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id)"
"public.story_drafts" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id)"
"public.story_drafts" }o--o| "public.story_creation_requests" : "FOREIGN KEY (generation_request_id) REFERENCES story_creation_requests(request_id)"
"public.admin_accounts" |o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.admin_audit_logs" }o--|| "public.users" : "FOREIGN KEY (admin_user_id) REFERENCES users(id)"
"public.credit_admin_adjustments" }o--|| "public.users" : "FOREIGN KEY (admin_user_id) REFERENCES users(id)"
"public.credit_admin_adjustments" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id)"
"public.credit_admin_adjustments" }o--o| "public.credit_transactions" : "FOREIGN KEY (transaction_id) REFERENCES credit_transactions(id)"
"public.push_delivery_results" }o--o| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id)"
"public.push_delivery_results" }o--o| "public.push_campaigns" : "FOREIGN KEY (campaign_id) REFERENCES push_campaigns(id)"
"public.notices" }o--|| "public.users" : "FOREIGN KEY (created_by_user_id) REFERENCES users(id)"
"public.user_notifications" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.story_chat_summaries" }o--|| "public.story_chats" : "FOREIGN KEY (chat_id) REFERENCES story_chats(id)"
"public.home_section_genres" }o--|| "public.home_sections" : "FOREIGN KEY (section_id) REFERENCES home_sections(id) ON DELETE CASCADE"
"public.home_section_stories" }o--|| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE CASCADE"
"public.home_section_stories" }o--|| "public.home_sections" : "FOREIGN KEY (section_id) REFERENCES home_sections(id) ON DELETE CASCADE"
"public.user_blocks" }o--o| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id) ON DELETE SET NULL"
"public.user_blocks" }o--|| "public.users" : "FOREIGN KEY (blocked_user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.user_blocks" }o--|| "public.users" : "FOREIGN KEY (blocker_user_id) REFERENCES users(id) ON DELETE CASCADE"

"public.story_creation_tags" {
  bigint id
  varchar_50_ tag_type
  varchar_30_ name
  varchar_20_ tag_source
  integer sort_order
  boolean is_active
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
  varchar_60_ normalized_name
  integer featured_order
}
"public.story_creation_sessions" {
  bigint id
  bigint user_id
  bigint story_id
  varchar_30_ status
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
  uuid creation_request_id
  uuid storyline_request_id
  bigint storyline_ai_call_log_id FK
}
"public.story_creation_session_tags" {
  bigint id
  bigint creation_session_id FK
  bigint tag_id FK
  timestamp_with_time_zone created_at
  bigint character_id FK
}
"public.story_creation_storylines" {
  bigint id
  bigint creation_session_id FK
  text storyline_text
  smallint storyline_order
  boolean is_selected
  timestamp_with_time_zone created_at
}
"public.story_creation_storyline_recommended_infos" {
  bigint id
  bigint storyline_id FK
  text info_text
  smallint info_order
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
"public.story_suggested_inputs" {
  bigint id
  bigint start_setting_id FK
  text input_text
  smallint input_order
  timestamp_with_time_zone created_at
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
"public.story_creation_storyline_ratings" {
  bigint id
  bigint storyline_id FK
  varchar_8_ rating
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
}
"public.feedbacks" {
  bigint id
  bigint user_id
  text body
  varchar_320_ email
  varchar_20_ platform
  varchar_50_ app_version
  timestamp_with_time_zone created_at
  varchar_512_ user_agent
}
"public.ai_call_logs" {
  bigint id
  varchar_128_ request_id
  varchar_50_ caller_service
  varchar_40_ feature
  varchar_64_ device_id_hash
  varchar_128_ session_id
  bigint story_id
  uuid chat_id
  integer turn_number
  varchar_40_ provider
  varchar_100_ model
  varchar_40_ prompt_template_version
  varchar_16_ status
  bigint latency_ms
  integer input_token_count
  integer output_token_count
  integer retry_count
  varchar_100_ error_code
  varchar_64_ sentry_event_id
  timestamp_with_time_zone created_at
  timestamp_with_time_zone completed_at
  jsonb prompt_versions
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
"public.social_accounts" {
  bigint id
  bigint user_id FK
  varchar_20_ provider
  varchar_255_ provider_user_id
  varchar_255_ email
  timestamp_with_time_zone connected_at
  timestamp_with_time_zone last_login_at
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
  timestamp_with_time_zone deleted_at
  text apple_refresh_token
}
"public.lorebooks" {
  bigint id
  varchar_100_ name
  varchar_50_ genre
  text content
  integer sort_order
  boolean is_active
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
}
"public.story_lorebooks" {
  bigint id
  bigint story_id FK
  bigint lorebook_id FK
  smallint sort_order
  timestamp_with_time_zone created_at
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
"public.credit_wallets" {
  bigint id
  bigint user_id FK
  bigint balance
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
}
"public.credit_transactions" {
  bigint id
  bigint user_id FK
  bigint amount
  varchar_30_ reason
  varchar_30_ ref_type
  bigint ref_id
  varchar_255_ idempotency_key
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
"public.story_message_versions" {
  bigint id
  bigint message_id FK
  integer version_number
  text content
  text choices
  timestamp_with_time_zone created_at
  bigint credit_transaction_id FK
}
"public.credit_lots" {
  bigint id
  bigint user_id FK
  bigint transaction_id FK
  bigint original_amount
  bigint remaining
  timestamp_with_time_zone expires_at
  timestamp_with_time_zone created_at
}
"public.story_chat_main_events" {
  bigint id
  bigint chat_id FK
  bigint main_event_id FK
  timestamp_with_time_zone created_at
}
"public.user_story_ending_reaches" {
  bigint id
  bigint user_id FK
  bigint story_id FK
  bigint ending_id FK
  timestamp_with_time_zone created_at
  varchar_100_ ending_name_snapshot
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
"public.image_preset_genres" {
  bigint image_preset_id FK
  bigint tag_id FK
}
"public.story_creation_requests" {
  bigint id
  uuid request_id
  bigint user_id
  varchar_64_ device_id_hash
  varchar_32_ stage
  varchar_16_ status
  text result_json
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
  uuid parent_request_id
  uuid attempted_parent_creation_id
  varchar_32_ parent_link_error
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
"public.story_creation_characters" {
  bigint id
  bigint creation_session_id FK
  varchar_30_ role
  varchar_30_ name
  varchar_10_ gender
  smallint sort_order
  timestamp_with_time_zone created_at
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
"public.credit_policies" {
  varchar_50_ policy_key
  bigint amount
  timestamp_with_time_zone effective_until
  timestamp_with_time_zone updated_at
}
"public.story_public_snapshots" {
  bigint story_id FK
  jsonb snapshot
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
}
"public.device_push_tokens" {
  bigint id
  bigint user_id FK
  varchar_512_ token
  varchar_16_ platform
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
}
"public.push_message_templates" {
  bigint id
  varchar_64_ template_key
  varchar_100_ title
  varchar_300_ body
  timestamp_with_time_zone effective_from
  timestamp_with_time_zone effective_until
  timestamp_with_time_zone created_at
}
"public.story_character_images" {
  bigint id
  uuid public_id
  bigint character_id FK
  varchar_120_ image_name
  text image_url
  integer sort_order
  varchar_20_ moderation_status
  timestamp_with_time_zone created_at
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
"public.credit_orders" {
  bigint id
  uuid public_id
  bigint user_id FK
  varchar_32_ product_id
  varchar_20_ provider
  varchar_20_ status
  bigint price_krw
  bigint credit_amount
  varchar_255_ provider_ref
  bigint credit_transaction_id FK
  timestamp_with_time_zone created_at
  timestamp_with_time_zone completed_at
  timestamp_with_time_zone refunded_at
  bigint reversal_shortfall
  varchar_4096_ consume_token
  timestamp_with_time_zone provider_event_at
  boolean sandbox
  varchar_16_ request_platform
  varchar_2_ request_country
  varchar_8_ request_language
  varchar_50_ request_app_version
}
"public.groble_refund_marks" {
  varchar_255_ merchant_uid
  timestamp_with_time_zone created_at
  bigint refund_amount
}
"public.user_consents" {
  bigint user_id FK
  varchar_20_ doc_type
  varchar_20_ version
  timestamp_with_time_zone agreed_at
}
"public.guest_consents" {
  varchar_64_ device_id_hash
  varchar_20_ doc_type
  varchar_20_ version
  timestamp_with_time_zone agreed_at
}
"public.push_outbox" {
  bigint id
  varchar_255_ message_id
  jsonb payload
  varchar_16_ status
  integer attempts
  timestamp_with_time_zone next_attempt_at
  timestamp_with_time_zone created_at
  timestamp_with_time_zone published_at
  varchar_55_ trace_parent
  varchar_512_ trace_state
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
"public.story_creation_tag_aliases" {
  bigint id
  bigint tag_id FK
  varchar_30_ alias
  varchar_60_ normalized_alias
}
"public.user_personas" {
  bigint id
  uuid public_id
  bigint user_id FK
  text name
  text description
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
  timestamp_with_time_zone deleted_at
}
"public.art_styles" {
  varchar_50_ code
  varchar_30_ name
  text description
  text preview_image_url
  integer sort_order
  boolean is_active
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
}
"public.story_drafts" {
  uuid id
  bigint user_id FK
  varchar_255_ mode
  varchar_255_ stage
  integer schema_version
  jsonb payload
  text title
  text one_line_intro
  text thumbnail_object_key
  uuid generation_request_id FK
  integer version
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
}
"public.admin_accounts" {
  bigint user_id FK
  timestamp_with_time_zone granted_at
}
"public.admin_audit_logs" {
  bigint id
  uuid public_id
  bigint admin_user_id FK
  varchar_10_ category
  varchar_50_ action
  varchar_30_ target_type
  varchar_255_ target_id
  varchar_500_ reason
  jsonb before_state
  jsonb after_state
  varchar_64_ request_id
  timestamp_with_time_zone created_at
}
"public.credit_admin_adjustments" {
  bigint id
  varchar_64_ idempotency_key
  bigint admin_user_id FK
  bigint user_id FK
  varchar_10_ type
  bigint requested_amount
  bigint applied_amount
  bigint shortfall
  bigint balance_after
  integer expires_in_days
  timestamp_with_time_zone expires_at
  bigint transaction_id FK
  timestamp_with_time_zone created_at
}
"public.push_delivery_results" {
  bigint id
  varchar_255_ message_id
  varchar_40_ type
  varchar_16_ kind
  bigint campaign_id FK
  bigint user_id FK
  varchar_16_ outcome
  varchar_40_ reason
  integer delivered_devices
  integer failed_devices
  timestamp_with_time_zone completed_at
}
"public.notices" {
  bigint id
  uuid public_id
  varchar_100_ title
  text body
  varchar_10_ status
  timestamp_with_time_zone published_at
  timestamp_with_time_zone notified_at
  bigint created_by_user_id FK
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
  varchar_16_ tag
  varchar_100_ notification_title
  varchar_300_ notification_body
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
"public.admin_analytics_daily_values" {
  bigint id
  varchar_64_ metric
  character_64_ params_hash
  jsonb params
  date metric_date
  jsonb value
  timestamp_with_time_zone fetched_at
  timestamp_with_time_zone finalized_at
}
"public.admin_analytics_range_values" {
  bigint id
  varchar_64_ metric
  character_64_ params_hash
  jsonb params
  date range_from
  date range_to
  jsonb value
  timestamp_with_time_zone fetched_at
  timestamp_with_time_zone finalized_at
}
"public.user_notifications" {
  bigint id
  uuid public_id
  bigint user_id FK
  varchar_255_ message_key
  varchar_40_ type
  varchar_16_ category
  varchar_120_ title
  varchar_300_ body
  varchar_512_ deep_link
  uuid story_public_id
  uuid notice_public_id
  varchar_16_ notice_tag
  timestamp_with_time_zone created_at
  timestamp_with_time_zone read_at
}
"public.story_chat_summaries" {
  bigint id
  bigint chat_id FK
  integer through_turn
  text summary
  timestamp_with_time_zone invalidated_at
  timestamp_with_time_zone created_at
}
"public.home_sections" {
  bigint id
  uuid public_id
  varchar_30_ name
  varchar_10_ source
  varchar_10_ sort_by
  boolean original_only
  integer item_limit
  boolean is_active
  integer sort_order
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
}
"public.home_section_genres" {
  bigint section_id FK
  varchar_30_ genre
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
"public.story_submissions_publish_archive" {
  bigint id
  uuid public_id
  bigint user_id
  bigint story_id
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
```

---

> Generated by [tbls](https://github.com/k1LoW/tbls)
