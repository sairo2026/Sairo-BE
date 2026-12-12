-- V80은 보관 규칙 설명만 갱신하므로 런타임에 새 권한을 부여하지 않고 적용 기록과 규칙 행이 있는지만 확인한다.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '80'
    ) OR NOT EXISTS (
        SELECT FROM public.legal_retention_rule WHERE rule_code = 'ENTERPRISE_LEAD_CLOSED'
    ) OR NOT EXISTS (
        SELECT FROM public.legal_retention_rule WHERE rule_code = 'ENTERPRISE_LEAD'
    ) THEN
        RAISE EXCEPTION 'V80 enterprise lead retention rules are missing';
    END IF;
END;
$$;
