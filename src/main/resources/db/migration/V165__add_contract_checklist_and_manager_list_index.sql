SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

CREATE TABLE public.contract_checklist_setting (
    office_id                BIGINT      NOT NULL REFERENCES public.office (id) ON DELETE CASCADE,
    item_kind                VARCHAR(20) NOT NULL
        CHECK (item_kind IN ('MOVE_OUT', 'UTILITY_SETTLEMENT', 'REPORT_FILING')),
    active                   BOOLEAN     NOT NULL,
    changed_at               TIMESTAMPTZ NOT NULL,
    changed_by_membership_id BIGINT      NOT NULL,
    PRIMARY KEY (office_id, item_kind),
    FOREIGN KEY (changed_by_membership_id, office_id)
        REFERENCES public.office_membership (id, office_id)
);

CREATE TABLE public.contract_checklist_record (
    contract_id               BIGINT      NOT NULL,
    item_kind                 VARCHAR(20) NOT NULL
        CHECK (item_kind IN ('MOVE_OUT', 'UTILITY_SETTLEMENT', 'REPORT_FILING')),
    version                   BIGINT      NOT NULL CHECK (version > 1),
    office_id                 BIGINT      NOT NULL,
    status                    VARCHAR(20) NOT NULL
        CHECK (status IN ('OPEN', 'DONE', 'NOT_APPLICABLE')),
    recorded_at               TIMESTAMPTZ NOT NULL,
    recorded_by_membership_id BIGINT      NOT NULL,
    PRIMARY KEY (contract_id, item_kind, version),
    FOREIGN KEY (contract_id, office_id)
        REFERENCES public.contract (id, office_id) ON DELETE CASCADE,
    FOREIGN KEY (recorded_by_membership_id, office_id)
        REFERENCES public.office_membership (id, office_id)
);

COMMENT ON TABLE public.contract_checklist_record IS '계약의 퇴거, 공과금 정산, 신고 확인 기록이다. 상태를 바꿀 때마다 한 줄을 더하고 지난 줄은 고치지 않는다';
COMMENT ON COLUMN public.contract_checklist_record.contract_id IS '대상 계약';
COMMENT ON COLUMN public.contract_checklist_record.item_kind IS '확인 항목. MOVE_OUT은 퇴거, UTILITY_SETTLEMENT는 공과금 정산, REPORT_FILING은 신고';
COMMENT ON COLUMN public.contract_checklist_record.version IS '항목별 기록 차례. 첫 기록이 2';
COMMENT ON COLUMN public.contract_checklist_record.status IS '확인 상태. OPEN은 확인 전, DONE은 확인함, NOT_APPLICABLE은 해당 없음';
COMMENT ON COLUMN public.contract_checklist_record.recorded_at IS '기록한 시각';
COMMENT ON COLUMN public.contract_checklist_record.recorded_by_membership_id IS '기록한 구성원';

DO $$
DECLARE
    expected constant text := 'CREATE INDEX ix_contract_list_manager_created ON public.contract'
        || ' USING btree (office_id, managing_membership_id, created_at DESC, id DESC)';
    existing oid := to_regclass('public.ix_contract_list_manager_created');
    deferred boolean := current_setting('sairo.defer_customer_phone_pair_backfill', true)
                        IS NOT DISTINCT FROM 'on';
BEGIN
    IF existing IS NULL THEN
        IF NOT deferred THEN
            EXECUTE expected;
        END IF;
    ELSIF NOT EXISTS (
        SELECT FROM pg_catalog.pg_index i
        WHERE i.indexrelid = existing
          AND pg_get_indexdef(i.indexrelid) = expected
          AND i.indislive AND (deferred OR (i.indisvalid AND i.indisready))
    ) THEN
        RAISE EXCEPTION 'V165 ix_contract_list_manager_created is invalid or has an unexpected definition';
    END IF;
END $$;
