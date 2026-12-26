-- 배포 뒤 전체 검증. Flyway 126 이력과 색인 정의·유효성을 함께 본다. 사전 빌드 점검은 verify-v126-index.sql이다.
-- 반드시 psql -X -qAt -v ON_ERROR_STOP=1 로 실행한다.
SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '126'
) AND EXISTS (
    SELECT
    FROM pg_catalog.pg_index i
    JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
    JOIN pg_catalog.pg_am am ON am.oid = c.relam
    WHERE i.indexrelid = to_regclass('public.ix_property_address_detail_key_trgm')
      AND i.indrelid = 'public.property'::regclass
      AND i.indisvalid AND i.indisready AND NOT i.indisunique
      AND i.indnatts = 1 AND i.indnkeyatts = 1
      AND i.indpred IS NULL
      AND am.amname = 'gin'
      AND pg_get_expr(i.indexprs, i.indrelid, false) IN (
            $e1$lower(regexp_replace((COALESCE(address_detail, ''::character varying))::text, '\s+'::text, ''::text, 'g'::text))$e1$,
            $e2$lower(regexp_replace(COALESCE(address_detail, ''::character varying), '\s+'::text, ''::text, 'g'::text))$e2$)
      AND (SELECT op.opcnamespace::regnamespace::text || '.' || op.opcname
           FROM pg_catalog.pg_opclass op WHERE op.oid = i.indclass[0]) = 'public.gin_trgm_ops'
);
