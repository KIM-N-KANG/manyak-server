-- KNK-2351 Google Play 인앱 결제: 주문 제공자에 GOOGLE_PLAY를 더하고 앱 주문의 제공자 참조와 소비 대기 토큰을 둔다.
ALTER TABLE credit_orders DROP CONSTRAINT ck_credit_orders_provider;
ALTER TABLE credit_orders ADD CONSTRAINT ck_credit_orders_provider
    CHECK (provider IN ('GROBLE', 'GOOGLE_PLAY'));
ALTER TABLE credit_orders ADD CONSTRAINT ck_credit_orders_app_provider_ref
    CHECK (provider = 'GROBLE' OR provider_ref IS NOT NULL);
-- Google Play 구매 토큰 원문. 소비가 끝나거나 주문이 환불 상태가 되면 NULL이다.
ALTER TABLE credit_orders ADD COLUMN consume_token varchar(4096);
