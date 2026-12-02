ALTER TABLE operator_account
    ADD COLUMN last_totp_counter BIGINT CHECK (last_totp_counter >= 0);

COMMENT ON COLUMN operator_account.last_totp_counter IS '마지막으로 성공한 운영자 일회용 인증 카운터';
