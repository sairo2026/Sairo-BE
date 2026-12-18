SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '111'
) AND EXISTS (
    SELECT FROM pg_catalog.pg_index
    WHERE indexrelid = to_regclass('public.ix_customer_office_name_secondary_contact_key')
      AND indrelid = 'public.customer'::regclass
      AND indisvalid AND indisready AND indnkeyatts = 3
);
