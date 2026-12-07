-- 사무소별 임대 만기 알림 기간(만기까지 남은 일수)이다. NULL이면 기본 90, 30, 7일을 쓴다.
ALTER TABLE office
    ADD COLUMN expiry_notice_lead_days SMALLINT[],
    ADD CONSTRAINT ck_office_expiry_notice_lead_days CHECK (
        expiry_notice_lead_days IS NULL OR (
            cardinality(expiry_notice_lead_days) BETWEEN 1 AND 6
            AND 1 <= ALL (expiry_notice_lead_days)
            AND 365 >= ALL (expiry_notice_lead_days)
            AND array_position(expiry_notice_lead_days, NULL) IS NULL
        )
    );