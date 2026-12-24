-- 구성원의 법적 신분(중개보조원 여부)을 대표가 확인한 사실로 따로 기록한다. 계정 역할과는 별개 값이다.
-- 열만 더하는 추가형이고 기존 행은 건드리지 않아 NULL(미기록)로 남으므로 이전 이미지도 그대로 동작한다.
SET LOCAL lock_timeout = '3s';

ALTER TABLE office_membership
    ADD COLUMN legal_identity VARCHAR(15),
    ADD COLUMN legal_identity_confirmed_by_membership_id BIGINT,
    ADD COLUMN legal_identity_confirmed_at TIMESTAMPTZ;

ALTER TABLE office_membership
    ADD CONSTRAINT ck_office_membership_legal_identity
        CHECK (legal_identity IN ('ASSISTANT', 'NOT_ASSISTANT', 'UNCONFIRMED')),
    ADD CONSTRAINT ck_office_membership_legal_identity_confirmation
        CHECK ((legal_identity IS NULL
                    AND legal_identity_confirmed_by_membership_id IS NULL
                    AND legal_identity_confirmed_at IS NULL)
            OR (legal_identity IS NOT NULL
                    AND legal_identity_confirmed_by_membership_id IS NOT NULL
                    AND legal_identity_confirmed_at IS NOT NULL)),
    ADD CONSTRAINT fk_office_membership_legal_identity_confirmed_by
        FOREIGN KEY (legal_identity_confirmed_by_membership_id, office_id)
        REFERENCES office_membership (id, office_id);

COMMENT ON COLUMN office_membership.legal_identity IS '대표가 확인해 기록한 법적 신분. ASSISTANT 중개보조원, NOT_ASSISTANT 중개보조원 아님, UNCONFIRMED 아직 확인하지 못함, NULL 미기록. 계정 역할(role)과 별개이며 자격번호로 자동 판정하지 않는다';
COMMENT ON COLUMN office_membership.legal_identity_confirmed_by_membership_id IS '법적 신분을 기록한 대표의 소속. 같은 사무소의 소속만 가리킨다';
COMMENT ON COLUMN office_membership.legal_identity_confirmed_at IS '법적 신분을 기록한 시각';
