-- KNK-2362 App Store 인앱 결제: 주문 제공자에 APP_STORE를 더하고 환불과 환불 번복 알림의 기준 시각을 둔다.
-- 앱 주문의 provider_ref NOT NULL CHECK(ck_credit_orders_app_provider_ref)는 GROBLE 외 제공자를 모두 덮어 그대로 둔다.
ALTER TABLE credit_orders DROP CONSTRAINT ck_credit_orders_provider;
ALTER TABLE credit_orders ADD CONSTRAINT ck_credit_orders_provider
    CHECK (provider IN ('GROBLE', 'GOOGLE_PLAY', 'APP_STORE'));
-- 주문이 마지막으로 본 App Store 환불(거래의 취소 시각)이나 환불 번복(알림의 서명 시각)의 기준 시각. 그 외는 NULL이다.
ALTER TABLE credit_orders ADD COLUMN provider_event_at timestamptz;
