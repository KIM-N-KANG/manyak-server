-- KNK-2363: 탈퇴 때 철회할 Apple 갱신 토큰의 암호문(AES-256-GCM, 애플리케이션이 암호화). 탈퇴 시 NULL로 지운다.
ALTER TABLE social_accounts ADD COLUMN apple_refresh_token text NULL;

ALTER TABLE social_accounts
    ADD CONSTRAINT chk_social_accounts_apple_refresh_token_provider
        CHECK (apple_refresh_token IS NULL OR provider = 'APPLE');

COMMENT ON COLUMN social_accounts.apple_refresh_token IS
    'Apple 갱신 토큰 암호문(v1:base64(IV||암호문)). 키는 MANYAK_APPLE_TOKEN_ENCRYPTION_KEY. 탈퇴 시 NULL';
