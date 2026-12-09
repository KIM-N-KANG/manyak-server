# public.credit_orders

## Columns

| Name | Type | Default | Nullable | Children | Parents | Comment |
| ---- | ---- | ------- | -------- | -------- | ------- | ------- |
| id | bigint | nextval('credit_orders_id_seq'::regclass) | false |  |  |  |
| public_id | uuid |  | false |  |  |  |
| user_id | bigint |  | false |  | [public.users](public.users.md) |  |
| product_id | varchar(32) |  | false |  |  |  |
| provider | varchar(20) |  | false |  |  |  |
| status | varchar(20) |  | false |  |  |  |
| price_krw | bigint |  | false |  |  |  |
| credit_amount | bigint |  | false |  |  |  |
| provider_ref | varchar(255) |  | true |  |  |  |
| credit_transaction_id | bigint |  | true |  | [public.credit_transactions](public.credit_transactions.md) |  |
| created_at | timestamp with time zone | now() | false |  |  |  |
| completed_at | timestamp with time zone |  | true |  |  |  |
| refunded_at | timestamp with time zone |  | true |  |  |  |
| reversal_shortfall | bigint |  | true |  |  |  |
| consume_token | varchar(4096) |  | true |  |  |  |
| provider_event_at | timestamp with time zone |  | true |  |  |  |
| sandbox | boolean | false | false |  |  |  |
| request_platform | varchar(16) |  | true |  |  |  |
| request_country | varchar(2) |  | true |  |  |  |
| request_language | varchar(8) |  | true |  |  |  |
| request_app_version | varchar(50) |  | true |  |  |  |

## Constraints

| Name | Type | Definition |
| ---- | ---- | ---------- |
| ck_credit_orders_app_provider_ref | CHECK | CHECK ((((provider)::text = 'GROBLE'::text) OR (provider_ref IS NOT NULL))) |
| ck_credit_orders_provider | CHECK | CHECK (((provider)::text = ANY ((ARRAY['GROBLE'::character varying, 'GOOGLE_PLAY'::character varying, 'APP_STORE'::character varying])::text[]))) |
| ck_credit_orders_status | CHECK | CHECK (((status)::text = ANY ((ARRAY['PENDING'::character varying, 'COMPLETED'::character varying, 'REFUNDED'::character varying])::text[]))) |
| credit_orders_user_id_fkey | FOREIGN KEY | FOREIGN KEY (user_id) REFERENCES users(id) |
| credit_orders_credit_transaction_id_fkey | FOREIGN KEY | FOREIGN KEY (credit_transaction_id) REFERENCES credit_transactions(id) |
| credit_orders_pkey | PRIMARY KEY | PRIMARY KEY (id) |
| credit_orders_public_id_key | UNIQUE | UNIQUE (public_id) |
| credit_orders_provider_ref_key | UNIQUE | UNIQUE (provider_ref) |

## Indexes

| Name | Definition |
| ---- | ---------- |
| credit_orders_pkey | CREATE UNIQUE INDEX credit_orders_pkey ON public.credit_orders USING btree (id) |
| credit_orders_public_id_key | CREATE UNIQUE INDEX credit_orders_public_id_key ON public.credit_orders USING btree (public_id) |
| credit_orders_provider_ref_key | CREATE UNIQUE INDEX credit_orders_provider_ref_key ON public.credit_orders USING btree (provider_ref) |
| idx_credit_orders_user_created_at | CREATE INDEX idx_credit_orders_user_created_at ON public.credit_orders USING btree (user_id, created_at DESC) |
| idx_credit_orders_admin_completed_public | CREATE INDEX idx_credit_orders_admin_completed_public ON public.credit_orders USING btree (completed_at DESC NULLS LAST, public_id) WHERE (completed_at IS NOT NULL) |
| idx_credit_orders_admin_user_completed | CREATE INDEX idx_credit_orders_admin_user_completed ON public.credit_orders USING btree (user_id, completed_at) INCLUDE (status, price_krw) |

## Relations

```mermaid
erDiagram

"public.credit_orders" }o--|| "public.users" : "FOREIGN KEY (user_id) REFERENCES users(id)"
"public.credit_orders" }o--o| "public.credit_transactions" : "FOREIGN KEY (credit_transaction_id) REFERENCES credit_transactions(id)"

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
```

---

> Generated by [tbls](https://github.com/k1LoW/tbls)
