\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '30min';
SELECT pg_advisory_lock(hashtextextended('sairo.property_address_detail_search.v126', 0));
SELECT pg_advisory_lock(hashtextextended('sairo.office_list_indexes', 0));

DO $$
BEGIN
    IF NOT (SELECT count(*) = 1 AND bool_and(success AND script = 'V166__allow_property_photo_part_upload.sql')
        FROM public.flyway_schema_history WHERE version = '166') THEN
        RAISE EXCEPTION 'V166 requires its migration';
    END IF;
    IF EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.ix_property_photo_object_key')
          AND (i.indrelid <> 'public.property_photo'::regclass
               OR pg_get_indexdef(i.indexrelid) <> 'CREATE INDEX ix_property_photo_object_key ON public.property_photo USING btree (object_key)')) THEN
        RAISE EXCEPTION 'V166 index has an unexpected definition';
    END IF;
END $$;

SELECT 'DROP INDEX CONCURRENTLY public.ix_property_photo_object_key'
FROM pg_index i
WHERE i.indexrelid = to_regclass('public.ix_property_photo_object_key') AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_photo_object_key ON public.property_photo (object_key);
COMMENT ON INDEX public.ix_property_photo_object_key IS '지운 사진의 파일을 다른 사진이 쓰는지 표를 모두 읽지 않고 찾는 색인이다';

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.ix_property_photo_object_key')
          AND i.indisvalid AND i.indisready AND i.indislive) THEN
        RAISE EXCEPTION 'V166 did not finish with a valid index';
    END IF;
END $$;

SELECT pg_advisory_unlock(hashtextextended('sairo.office_list_indexes', 0));
SELECT pg_advisory_unlock(hashtextextended('sairo.property_address_detail_search.v126', 0));
