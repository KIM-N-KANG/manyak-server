# public.push_campaigns

## Columns

| Name | Type | Default | Nullable | Children | Parents | Comment |
| ---- | ---- | ------- | -------- | -------- | ------- | ------- |
| id | bigint | nextval('push_campaigns_id_seq'::regclass) | false | [public.push_delivery_results](public.push_delivery_results.md) |  |  |
| public_id | uuid |  | false |  |  |  |
| title | varchar(100) |  | false |  |  |  |
| body | varchar(300) |  | false |  |  |  |
| scheduled_at | timestamp with time zone |  | false |  |  |  |
| status | varchar(20) |  | false |  |  |  |
| target_count | integer |  | true |  |  |  |
| sent_count | integer |  | true |  |  |  |
| skipped_count | integer |  | true |  |  |  |
| started_at | timestamp with time zone |  | true |  |  | 선점 시각. 전송 시간 초과 및 회차 종료 소유권 판정 기준 |
| finished_at | timestamp with time zone |  | true |  |  |  |
| created_at | timestamp with time zone | now() | false |  |  |  |
| kind | varchar(16) | 'MARKETING'::character varying | false |  |  | 서비스 알림 또는 광고 알림. 기존 캠페인은 광고 종류 |
| notice_id | bigint |  | true |  | [public.notices](public.notices.md) | 캠페인에 연결한 공지. 같은 공지에 여러 캠페인 허용 |
| story_id | bigint |  | true |  | [public.stories](public.stories.md) | 프로모션 이동 대상 스토리. 없으면 NULL |
| notice_tag | varchar(16) |  | true |  |  |  |
| deep_link_included | boolean |  | true |  |  |  |
| failure_reason | varchar(40) |  | true |  |  | 발송 없이 실패한 사유. 재실행하면 NULL |

## Constraints

| Name | Type | Definition |
| ---- | ---- | ---------- |
| ck_push_campaigns_failure_reason | CHECK | CHECK (((failure_reason)::text = 'NOTICE_NOT_PUBLISHED'::text)) |
| ck_push_campaigns_kind | CHECK | CHECK (((kind)::text = ANY ((ARRAY['SERVICE'::character varying, 'MARKETING'::character varying])::text[]))) |
| ck_push_campaigns_status | CHECK | CHECK (((status)::text = ANY ((ARRAY['SCHEDULED'::character varying, 'SENDING'::character varying, 'SENT'::character varying, 'CANCELED'::character varying, 'FAILED'::character varying])::text[]))) |
| push_campaigns_notice_tag_check | CHECK | CHECK (((notice_tag)::text = ANY ((ARRAY['SERVICE'::character varying, 'UPDATE'::character varying, 'MAINTENANCE'::character varying, 'EVENT'::character varying, 'PROMOTION'::character varying])::text[]))) |
| push_campaigns_story_id_fkey | FOREIGN KEY | FOREIGN KEY (story_id) REFERENCES stories(id) |
| push_campaigns_pkey | PRIMARY KEY | PRIMARY KEY (id) |
| push_campaigns_public_id_key | UNIQUE | UNIQUE (public_id) |
| push_campaigns_notice_id_fkey | FOREIGN KEY | FOREIGN KEY (notice_id) REFERENCES notices(id) |

## Indexes

| Name | Definition |
| ---- | ---------- |
| push_campaigns_pkey | CREATE UNIQUE INDEX push_campaigns_pkey ON public.push_campaigns USING btree (id) |
| push_campaigns_public_id_key | CREATE UNIQUE INDEX push_campaigns_public_id_key ON public.push_campaigns USING btree (public_id) |
| idx_push_campaigns_status_scheduled_at | CREATE INDEX idx_push_campaigns_status_scheduled_at ON public.push_campaigns USING btree (status, scheduled_at) |

## Relations

```mermaid
erDiagram

"public.push_delivery_results" }o--o| "public.push_campaigns" : "FOREIGN KEY (campaign_id) REFERENCES push_campaigns(id)"
"public.push_campaigns" }o--o| "public.notices" : "FOREIGN KEY (notice_id) REFERENCES notices(id)"
"public.push_campaigns" }o--o| "public.stories" : "FOREIGN KEY (story_id) REFERENCES stories(id)"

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
