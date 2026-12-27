-- Hold both session locks through preflight and concurrent index statements.
-- Acquire the runtime writer's lock first, the same order for build and rollback.
SELECT pg_try_advisory_lock(hashtextextended('sairo.property_address_detail_search.v126', 0))
  AS runtime_lock \gset
\if :runtime_lock
\else
  DO $$ BEGIN RAISE EXCEPTION 'Database runtime migration lock is held'; END $$;
\endif
SELECT pg_try_advisory_lock(hashtextextended('sairo.office_list_indexes', 0)) AS list_index_lock \gset
\if :list_index_lock
\else
  DO $$ BEGIN RAISE EXCEPTION 'List index change lock is held'; END $$;
\endif
