# public.users

## Columns

| Name | Type | Default | Nullable | Children | Parents | Comment |
| ---- | ---- | ------- | -------- | -------- | ------- | ------- |
| id | bigint | nextval('users_id_seq'::regclass) | false | [public.users](public.users.md) [public.social_accounts](public.social_accounts.md) [public.credit_wallets](public.credit_wallets.md) [public.credit_transactions](public.credit_transactions.md) [public.credit_lots](public.credit_lots.md) [public.user_story_ending_reaches](public.user_story_ending_reaches.md) [public.story_likes](public.story_likes.md) [public.story_reports](public.story_reports.md) [public.device_push_tokens](public.device_push_tokens.md) [public.credit_orders](public.credit_orders.md) [public.user_consents](public.user_consents.md) [public.story_submissions](public.story_submissions.md) [public.user_personas](public.user_personas.md) [public.story_drafts](public.story_drafts.md) [public.admin_accounts](public.admin_accounts.md) [public.admin_audit_logs](public.admin_audit_logs.md) [public.credit_admin_adjustments](public.credit_admin_adjustments.md) [public.push_delivery_results](public.push_delivery_results.md) [public.notices](public.notices.md) [public.user_notifications](public.user_notifications.md) [public.user_blocks](public.user_blocks.md) |  |  |
| public_id | uuid | gen_random_uuid() | false |  |  |  |
| nickname | varchar(50) |  | false |  |  |  |
| profile_image_url | text |  | true |  |  |  |
| profile_thumbnail_base64 | text |  | true |  |  |  |
| status | varchar(20) | 'ACTIVE'::character varying | false |  |  |  |
| created_at | timestamp with time zone | now() | false |  |  |  |
| updated_at | timestamp with time zone | now() | false |  |  |  |
| deleted_at | timestamp with time zone |  | true |  |  |  |
| invite_code | varchar(16) |  | true |  |  |  |
| inviter_user_id | bigint |  | true |  | [public.users](public.users.md) |  |
| migrated_at | timestamp with time zone |  | true |  |  |  |
| migration_attempts | integer | 0 | false |  |  |  |
| member_trial_seeded_at | timestamp with time zone |  | true |  |  |  |
| rejoined_at | timestamp with time zone |  | true |  |  |  |
| reward_identity_user_id | bigint |  | true |  |  |  |
| withdrawn_from_status | varchar(20) |  | true |  |  |  |
| service_push_enabled | boolean | true | false |  |  |  |
| marketing_push_agreed_at | timestamp with time zone |  | true |  |  |  |
| marketing_push_night_agreed_at | timestamp with time zone |  | true |  |  |  |

## Constraints

| Name | Type | Definition |
| ---- | ---- | ---------- |
| ck_users_status | CHECK | CHECK (((status)::text = ANY ((ARRAY['ACTIVE'::character varying, 'SUSPENDED'::character varying, 'DELETED'::character varying])::text[]))) |
| fk_users_inviter_user_id | FOREIGN KEY | FOREIGN KEY (inviter_user_id) REFERENCES users(id) ON DELETE SET NULL |
| users_pkey | PRIMARY KEY | PRIMARY KEY (id) |
| uq_users_public_id | UNIQUE | UNIQUE (public_id) |
| uq_users_invite_code | UNIQUE | UNIQUE (invite_code) |

## Indexes

| Name | Definition |
| ---- | ---------- |
| users_pkey | CREATE UNIQUE INDEX users_pkey ON public.users USING btree (id) |
| uq_users_public_id | CREATE UNIQUE INDEX uq_users_public_id ON public.users USING btree (public_id) |
| uq_users_invite_code | CREATE UNIQUE INDEX uq_users_invite_code ON public.users USING btree (invite_code) |
| uq_users_nickname_key | CREATE UNIQUE INDEX uq_users_nickname_key ON public.users USING btree (replace(lower((nickname)::text), ' '::text, ''::text)) WHERE (deleted_at IS NULL) |
| idx_users_admin_created_public | CREATE INDEX idx_users_admin_created_public ON public.users USING btree (created_at DESC NULLS LAST, public_id) |

## Relations

```mermaid
erDiagram

"public.users" }o--o| "public.users" : "FOREIGN KEY (inviter_user_id) REFERENCES users(id) ON DELETE SET NULL"
"public.social_accounts" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.credit_wallets" |o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.credit_transactions" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.credit_lots" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.user_story_ending_reaches" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.story_likes" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.story_reports" }o--o| "public.users" : "FOREIGN KEY (resolved_by_user_id) REFERENCES users(id)"
"public.story_reports" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.device_push_tokens" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.credit_orders" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id)"
"public.user_consents" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id)"
"public.story_submissions" }o--o| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.user_personas" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id)"
"public.story_drafts" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id)"
"public.admin_accounts" |o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.admin_audit_logs" }o--|| "public.users" : "FOREIGN KEY (admin_user_id) REFERENCES users(id)"
"public.credit_admin_adjustments" }o--|| "public.users" : "FOREIGN KEY (admin_user_id) REFERENCES users(id)"
"public.credit_admin_adjustments" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id)"
"public.push_delivery_results" }o--o| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id)"
"public.notices" }o--|| "public.users" : "FOREIGN KEY (created_by_user_id) REFERENCES users(id)"
"public.user_notifications" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.user_blocks" }o--|| "public.users" : "FOREIGN KEY (blocked_user_id) REFERENCES users(id) ON DELETE CASCADE"
"public.user_blocks" }o--|| "public.users" : "FOREIGN KEY (blocker_user_id) REFERENCES users(id) ON DELETE CASCADE"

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
"public.credit_lots" {
  bigint id
  bigint user_id FK
  bigint transaction_id FK
  bigint original_amount
  bigint remaining
  timestamp_with_time_zone expires_at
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
"public.device_push_tokens" {
  bigint id
  bigint user_id FK
  varchar_512_ token
  varchar_16_ platform
  timestamp_with_time_zone created_at
  timestamp_with_time_zone updated_at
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
"public.user_consents" {
  bigint user_id FK
  varchar_20_ doc_type
  varchar_20_ version
  timestamp_with_time_zone agreed_at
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
"public.user_blocks" {
  bigint id
  uuid public_id
  bigint blocker_user_id FK
  bigint blocked_user_id FK
  bigint story_id FK
  timestamp_with_time_zone created_at
}
```

---

> Generated by [tbls](https://github.com/k1LoW/tbls)
