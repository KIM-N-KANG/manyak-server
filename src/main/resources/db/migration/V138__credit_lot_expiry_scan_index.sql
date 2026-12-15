-- Expiry cleanup scans due lots across wallets in bounded batches.
CREATE INDEX idx_credit_lots_expiry_due
    ON credit_lots (expires_at, user_id)
    WHERE remaining > 0 AND expires_at IS NOT NULL;
