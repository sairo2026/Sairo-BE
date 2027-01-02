-- split-migration: V170__add_push_delivery.sql
-- split-steps: apply
-- split-rollback: yes

SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '170')
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('push_delivery', ARRAY['id:bigint:identity-d', 'notification_id:bigint', 'device_id:bigint:null',
            'status:character varying(10)', 'attempt_count:integer:default',
            'next_attempt_at:timestamp with time zone:null', 'claim_token:uuid:null',
            'last_error_code:character varying(80):null', 'expires_at:timestamp with time zone',
            'accepted_at:timestamp with time zone:null', 'created_at:timestamp with time zone',
            'updated_at:timestamp with time zone']),
        ('app_user_push_preference', ARRAY['user_id:bigint', 'category:character varying(20)',
            'enabled:boolean', 'updated_at:timestamp with time zone']),
        ('notification_feed_state', ARRAY['name:character varying(20)',
            'active_since:timestamp with time zone', 'last_run_at:timestamp with time zone']),
        ('notification_event', ARRAY['event_key:character varying(120)', 'created_at:timestamp with time zone'])
    ) AS want(relation, columns)
    WHERE want.columns IS DISTINCT FROM (
        SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod)
                         || CASE WHEN attnotnull THEN '' ELSE ':null' END
                         || CASE WHEN atthasdef THEN ':default' ELSE '' END
                         || CASE WHEN attidentity = '' THEN '' ELSE ':identity-' || attidentity::text END ORDER BY attnum)
        FROM pg_attribute
        WHERE attrelid = to_regclass('public.' || want.relation) AND attnum > 0 AND NOT attisdropped)
)
AND (SELECT array_agg(a.attname::text || ':' || format_type(a.atttypid, a.atttypmod)
                      || CASE WHEN a.attnotnull THEN '' ELSE ':null' END
                      || coalesce(':' || pg_get_expr(d.adbin, d.adrelid), '') ORDER BY a.attname)
           = ARRAY['session_hash:character(64):null', 'token_kind:character varying(12):''FCM_TOKEN''::character varying']
     FROM pg_attribute a LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
     WHERE a.attrelid = to_regclass('public.mobile_device') AND a.attname IN ('token_kind', 'session_hash')
       AND NOT a.attisdropped)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_mobile_device_session', 'CREATE INDEX ix_mobile_device_session ON public.mobile_device USING btree (session_hash) WHERE (session_hash IS NOT NULL)'),
        ('uq_push_delivery_notification_device', 'CREATE UNIQUE INDEX uq_push_delivery_notification_device ON public.push_delivery USING btree (notification_id, device_id)'),
        ('ix_push_delivery_due', 'CREATE INDEX ix_push_delivery_due ON public.push_delivery USING btree (next_attempt_at, id) WHERE ((status)::text = ''PENDING''::text)'),
        ('ix_push_delivery_device', 'CREATE INDEX ix_push_delivery_device ON public.push_delivery USING btree (device_id) WHERE (device_id IS NOT NULL)'),
        ('ix_push_delivery_created', 'CREATE INDEX ix_push_delivery_created ON public.push_delivery USING btree (created_at)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('mobile_device', $d$CHECK (((token_kind)::text = ANY (ARRAY['FCM_TOKEN'::character varying, 'FID'::character varying])))$d$),
        ('push_delivery', $d$PRIMARY KEY (id)$d$),
        ('push_delivery', $d$UNIQUE (notification_id, device_id)$d$),
        ('push_delivery', $d$FOREIGN KEY (notification_id) REFERENCES notification(id) ON DELETE CASCADE$d$),
        ('push_delivery', $d$FOREIGN KEY (device_id) REFERENCES mobile_device(id) ON DELETE SET NULL$d$),
        ('push_delivery', $d$CHECK (((status)::text = ANY (ARRAY['PENDING'::character varying, 'ACCEPTED'::character varying, 'FAILED'::character varying, 'EXPIRED'::character varying, 'SKIPPED'::character varying])))$d$),
        ('push_delivery', $d$CHECK ((attempt_count >= 0))$d$),
        ('push_delivery', $d$CHECK ((((status)::text = 'PENDING'::text) = (next_attempt_at IS NOT NULL)))$d$),
        ('push_delivery', $d$CHECK ((((status)::text = 'ACCEPTED'::text) = (accepted_at IS NOT NULL)))$d$),
        ('app_user_push_preference', $d$PRIMARY KEY (user_id, category)$d$),
        ('app_user_push_preference', $d$FOREIGN KEY (user_id) REFERENCES app_user(id) ON DELETE CASCADE$d$),
        ('notification_feed_state', $d$PRIMARY KEY (name)$d$),
        ('notification_event', $d$PRIMARY KEY (event_key)$d$)
    ) AS want(relation, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_constraint c
        WHERE c.conrelid = to_regclass('public.' || want.relation) AND c.convalidated
          AND regexp_replace(regexp_replace(regexp_replace(pg_get_constraintdef(c.oid), '\s+', ' ', 'g'),
                  '\(\(ARRAY\[([^]]*)\]\)::text\[\]\)', '(ARRAY[\1])', 'g'),
                  '\((''[^'']*''::character varying)\)::text', '\1', 'g') = want.definition)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('push_delivery', 'sairo_member_runtime', ARRAY['SELECT','INSERT','UPDATE','DELETE'], ARRAY['SELECT','INSERT','UPDATE']),
        ('push_delivery', 'sairo_operator_runtime', ARRAY[]::text[], ARRAY[]::text[]),
        ('app_user_push_preference', 'sairo_member_runtime', ARRAY['SELECT','INSERT','UPDATE'], ARRAY['SELECT','INSERT','UPDATE']),
        ('app_user_push_preference', 'sairo_operator_runtime', ARRAY['DELETE'], ARRAY['SELECT']),
        ('notification_feed_state', 'sairo_member_runtime', ARRAY['SELECT','INSERT','UPDATE'], ARRAY['SELECT','INSERT','UPDATE']),
        ('notification_feed_state', 'sairo_operator_runtime', ARRAY[]::text[], ARRAY[]::text[]),
        ('notification_event', 'sairo_member_runtime', ARRAY['SELECT','INSERT','DELETE'], ARRAY['SELECT','INSERT']),
        ('notification_event', 'sairo_operator_runtime', ARRAY[]::text[], ARRAY[]::text[])
    ) AS want(relation, role_name, allowed, allowed_columns)
    CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER','MAINTAIN']) AS privilege
    WHERE has_table_privilege(want.role_name, to_regclass('public.' || want.relation), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed))
       OR CASE WHEN privilege IN ('SELECT','INSERT','UPDATE','REFERENCES') THEN
              has_any_column_privilege(want.role_name, to_regclass('public.' || want.relation), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed_columns)) ELSE false END
)
AND (SELECT array_agg(attname::text) = ARRAY['user_id']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.app_user_push_preference') AND attnum > 0 AND NOT attisdropped
       AND has_column_privilege('sairo_operator_runtime', attrelid, attnum, 'SELECT'))
AND has_column_privilege('sairo_operator_runtime', to_regclass('public.mobile_device'), 'session_hash', 'SELECT')
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE (acl.grantee = 0 OR (acl.is_grantable AND acl.grantee IN (
              to_regrole('sairo_member_runtime')::oid, to_regrole('sairo_operator_runtime')::oid)))
      AND c.oid IN (to_regclass('public.push_delivery'), to_regclass('public.push_delivery_id_seq'),
                    to_regclass('public.app_user_push_preference'), to_regclass('public.notification_feed_state'),
                    to_regclass('public.notification_event'))
)
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.push_delivery_id_seq'), 'SELECT,UPDATE,USAGE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.push_delivery_id_seq'), 'SELECT,UPDATE,USAGE');
