ALTER TABLE notification_delivery ADD COLUMN event_code VARCHAR(60);
ALTER TABLE notification_delivery ADD COLUMN email_subject VARCHAR(200);
ALTER TABLE notification_delivery ADD COLUMN email_body TEXT;

ALTER TABLE notification_delivery ADD CONSTRAINT ck_notification_delivery_email_content CHECK (
    (email_subject IS NULL OR length(btrim(email_subject)) > 0)
    AND (email_body IS NULL OR (length(btrim(email_body)) > 0 AND length(email_body) <= 8000))
    AND (event_code IS NULL OR event_code ~ '^[A-Z][A-Z0-9_]*$')
);

COMMENT ON COLUMN notification_delivery.event_code IS '알림을 만든 사건의 코드다. 청구 안내 템플릿 이름과 같다. 발송 직전에 구독 상태가 사건과 아직 맞는지 확인하는 기준이며 값이 없는 행은 알림 종류만으로 보낸다';
COMMENT ON COLUMN notification_delivery.email_subject IS '메일 제목이다. 알림을 남긴 시점에 서버 확정 값으로 채워 두며 값이 없으면 알림 종류별 공통 제목으로 보낸다';
COMMENT ON COLUMN notification_delivery.email_body IS '메일 본문이다. 알림함 문구보다 자세한 안내를 서버 확정 값으로 채워 둔 것이며 값이 없으면 알림함 문구에 공통 안내를 붙여 보낸다. 받는 사람 주소는 담지 않는다';
COMMENT ON COLUMN notification_delivery.status IS '전달 상태다. PENDING은 전달 대기, DELIVERED는 메일 공급자가 발송 요청을 받아들인 상태이며 받는 사람의 수신을 확인한 것은 아니다. FAILED는 재시도해도 소용없는 실패나 발송 직전 사건이 이미 달라져 보내지 않은 상태(last_error_code로 구분)이고, ABANDONED는 재시도를 모두 실패해 전달을 포기한 상태다';
COMMENT ON COLUMN notification_delivery.delivered_at IS '메일 공급자가 발송 요청을 받아들인 시각이다. DELIVERED일 때만 값이 있으며 수신 완료 시각이 아니다';
