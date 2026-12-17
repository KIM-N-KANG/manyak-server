# public.credit_transactions

## Columns

| Name | Type | Default | Nullable | Children | Parents | Comment |
| ---- | ---- | ------- | -------- | -------- | ------- | ------- |
| id | bigint | nextval('credit_transactions_id_seq'::regclass) | false | [public.story_messages](public.story_messages.md) [public.story_message_versions](public.story_message_versions.md) [public.credit_lots](public.credit_lots.md) [public.credit_orders](public.credit_orders.md) [public.credit_admin_adjustments](public.credit_admin_adjustments.md) |  |  |
| user_id | bigint |  | false |  | [public.users](public.users.md) |  |
| amount | bigint |  | false |  |  |  |
| reason | varchar(30) |  | false |  |  |  |
| ref_type | varchar(30) |  | true |  |  |  |
| ref_id | bigint |  | true |  |  |  |
| idempotency_key | varchar(255) |  | true |  |  |  |
| created_at | timestamp with time zone | now() | false |  |  |  |

## Constraints

| Name | Type | Definition |
| ---- | ---- | ---------- |
| ck_credit_transactions_amount | CHECK | CHECK ((amount <> 0)) |
| ck_credit_transactions_reason | CHECK | CHECK (((reason)::text = ANY ((ARRAY['SIGNUP_REWARD'::character varying, 'INVITE_REWARD'::character varying, 'ATTENDANCE_REWARD'::character varying, 'STORY_CREATION'::character varying, 'CHAT_TURN'::character varying, 'CHAT_IMAGE'::character varying, 'REFUND'::character varying, 'PURCHASE'::character varying, 'EXPIRE'::character varying, 'PURCHASE_REVERSAL'::character varying, 'ADMIN_GRANT'::character varying, 'ADMIN_REVOKE'::character varying])::text[]))) |
| credit_transactions_user_id_fkey | FOREIGN KEY | FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE |
| credit_transactions_pkey | PRIMARY KEY | PRIMARY KEY (id) |
| uq_credit_transactions_idempotency | UNIQUE | UNIQUE (idempotency_key) |

## Indexes

| Name | Definition |
| ---- | ---------- |
| credit_transactions_pkey | CREATE UNIQUE INDEX credit_transactions_pkey ON public.credit_transactions USING btree (id) |
| uq_credit_transactions_idempotency | CREATE UNIQUE INDEX uq_credit_transactions_idempotency ON public.credit_transactions USING btree (idempotency_key) |
| idx_credit_transactions_user | CREATE INDEX idx_credit_transactions_user ON public.credit_transactions USING btree (user_id) |
| idx_credit_transactions_ref | CREATE INDEX idx_credit_transactions_ref ON public.credit_transactions USING btree (user_id, ref_type, ref_id) |
| idx_credit_transactions_user_history | CREATE INDEX idx_credit_transactions_user_history ON public.credit_transactions USING btree (user_id, created_at DESC, id DESC) |
| idx_credit_transactions_admin_created | CREATE INDEX idx_credit_transactions_admin_created ON public.credit_transactions USING btree (created_at, user_id) INCLUDE (amount, reason) |
| idx_credit_transactions_admin_chat_ref | CREATE INDEX idx_credit_transactions_admin_chat_ref ON public.credit_transactions USING btree (ref_id, ref_type) INCLUDE (amount) WHERE ((amount < 0) AND ((reason)::text = ANY ((ARRAY['CHAT_TURN'::character varying, 'CHAT_IMAGE'::character varying])::text[]))) |
| idx_credit_transactions_chat_turn_created | CREATE INDEX idx_credit_transactions_chat_turn_created ON public.credit_transactions USING btree (id) WHERE ((ref_type)::text = 'CHAT_TURN'::text) |

## Relations

```mermaid
erDiagram

"public.story_messages" }o--o| "public.credit_transactions" : "FOREIGN KEY (credit_transaction_id) REFERENCES credit_transactions(id)"
"public.story_message_versions" }o--o| "public.credit_transactions" : "FOREIGN KEY (credit_transaction_id) REFERENCES credit_transactions(id)"
"public.credit_lots" }o--o| "public.credit_transactions" : "FOREIGN KEY (transaction_id) REFERENCES credit_transactions(id)"
"public.credit_orders" }o--o| "public.credit_transactions" : "FOREIGN KEY (credit_transaction_id) REFERENCES credit_transactions(id)"
"public.credit_admin_adjustments" }o--o| "public.credit_transactions" : "FOREIGN KEY (transaction_id) REFERENCES credit_transactions(id)"
"public.credit_transactions" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"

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
```

---

> Generated by [tbls](https://github.com/k1LoW/tbls)
