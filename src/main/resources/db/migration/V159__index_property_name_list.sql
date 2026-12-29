SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
DECLARE
    target record;
    existing oid;
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        FOR target IN
            SELECT * FROM (VALUES
                ('ix_property_office_name_active',
                 'ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NULL)'),
                ('ix_property_office_name_archived',
                 'ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NOT NULL)'),
                ('ix_property_office_building_key',
                 'ON public.property USING btree (office_id,'
                 || ' lower(regexp_replace(regexp_replace((COALESCE(address, ''''::character varying))::text,'
                 || ' ''\s+''::text, '' ''::text, ''g''::text),'
                 || ' ''(?<![0-9]) | (?![0-9])''::text, ''''::text, ''g''::text)), id DESC)'
                 || ' WHERE (deleted_at IS NULL)')
            ) AS indexes(name, definition)
        LOOP
            existing := to_regclass('public.' || target.name);
            IF existing IS NULL THEN
                EXECUTE format('CREATE INDEX %I %s', target.name, target.definition);
            ELSIF NOT EXISTS (
                SELECT FROM pg_catalog.pg_index i
                WHERE i.indexrelid = existing
                  AND i.indrelid = 'public.property'::regclass
                  AND i.indisvalid AND i.indisready
                  AND pg_get_indexdef(i.indexrelid)
                      = format('CREATE INDEX %I %s', target.name, target.definition)
            ) THEN
                RAISE EXCEPTION '% is invalid or has an unexpected definition', target.name;
            END IF;
        END LOOP;
    END IF;
END;
$$;
