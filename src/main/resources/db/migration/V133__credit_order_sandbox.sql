-- 운영 Sandbox 허용 회원(심사 계정)의 App Store Sandbox 거래로 만든 주문을 구분한다. 기존 주문과 그 밖의 제공자는 false다.
ALTER TABLE credit_orders ADD COLUMN sandbox boolean NOT NULL DEFAULT false;
