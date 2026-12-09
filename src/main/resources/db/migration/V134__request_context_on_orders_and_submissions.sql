-- KNK-2393 운영 Slack 알림: 요청 없이 생기는 알림(웹훅과 스토어 알림의 결제, 환불, 환불 번복, 비동기 검수 보류)의 3줄을
-- 원인 요청 때 저장한 값으로 채운다. 플랫폼(ios, android, web), 국가 코드(두 글자), 언어 코드, 앱 또는 웹 버전이다.
-- 모르면 NULL이고 IP 주소는 저장하지 않는다(platform 2-2, PAYMENT 3-2, MODERATION 3-2).
ALTER TABLE credit_orders
    ADD COLUMN request_platform varchar(16),
    ADD COLUMN request_country varchar(2),
    ADD COLUMN request_language varchar(8),
    ADD COLUMN request_app_version varchar(50);
ALTER TABLE story_submissions
    ADD COLUMN request_platform varchar(16),
    ADD COLUMN request_country varchar(2),
    ADD COLUMN request_language varchar(8),
    ADD COLUMN request_app_version varchar(50);
