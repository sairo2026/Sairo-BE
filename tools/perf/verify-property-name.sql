\ir require-property-fixture.sql

DO $$
DECLARE
    matching int;
BEGIN
    SELECT count(*) INTO matching
    FROM (VALUES
        ('ix_property_office_name_active', 'public.property'::regclass,
         'CREATE INDEX ix_property_office_name_active ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NULL)', 3),
        ('ix_property_office_name_archived', 'public.property'::regclass,
         'CREATE INDEX ix_property_office_name_archived ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NOT NULL)', 3)
    ) AS expected(name, tbl, definition, natts)
    JOIN pg_catalog.pg_index i ON i.indexrelid = to_regclass('public.' || expected.name)
    WHERE i.indrelid = expected.tbl
      AND i.indisvalid AND i.indisready AND NOT i.indisunique
      AND i.indnatts = expected.natts AND i.indnkeyatts = 3
      AND pg_get_indexdef(i.indexrelid) = expected.definition;
    IF matching <> 2 THEN
        RAISE EXCEPTION 'Expected both property name indexes with exact keys, order and predicates';
    END IF;
END;
$$;

SELECT indexrelid::regclass AS name, pg_relation_size(indexrelid) AS bytes
FROM pg_index
WHERE indexrelid IN ('public.ix_property_office_name_active'::regclass,
                     'public.ix_property_office_name_archived'::regclass)
ORDER BY 1;
