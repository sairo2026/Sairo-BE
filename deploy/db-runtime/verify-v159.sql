-- split-migration: V159__add_office_co_owner.sql
-- split-steps: apply
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history
    WHERE success AND script = 'V159__add_office_co_owner.sql'
)
AND EXISTS (
    SELECT FROM pg_class
    WHERE oid = to_regclass('public.office_co_owner') AND relkind = 'r' AND relpersistence = 'p'
      AND NOT relrowsecurity AND NOT relforcerowsecurity
)
AND to_regclass('public.office_co_owner_id_seq') IS NOT NULL
AND (SELECT array_agg(a.attname::text || ':' || format_type(a.atttypid, a.atttypmod) || ':' || a.attnotnull
                      || ':' || coalesce(pg_get_expr(d.adbin, d.adrelid), '') || ':' || a.attidentity::text
                      || a.attgenerated::text ORDER BY a.attnum)
           = ARRAY['id:bigint:true::d',
                   'office_id:bigint:true::',
                   'membership_id:bigint:true::',
                   'status:character varying(10):true::',
                   'can_manage_staff:boolean:true::',
                   'can_manage_consent:boolean:true::',
                   'granted_by_membership_id:bigint:true::',
                   'granted_at:timestamp with time zone:true::',
                   'suspended_at:timestamp with time zone:false::',
                   'ended_at:timestamp with time zone:false::',
                   'updated_at:timestamp with time zone:true::',
                   'version:bigint:true:1:']
        AND bool_and(a.attacl IS NULL)
     FROM pg_attribute a LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
     WHERE a.attrelid = to_regclass('public.office_co_owner') AND a.attnum > 0 AND NOT a.attisdropped)
AND (SELECT array_agg(pg_get_constraintdef(oid) ORDER BY pg_get_constraintdef(oid) COLLATE "C")
           = ARRAY['CHECK ((((status)::text = ''ENDED''::text) = (ended_at IS NOT NULL)))',
                   'CHECK (((status)::text = ANY ((ARRAY[''ACTIVE''::character varying, ''SUSPENDED''::character varying, ''ENDED''::character varying])::text[])))',
                   'CHECK ((can_manage_staff OR can_manage_consent))',
                   'CHECK ((granted_by_membership_id <> membership_id))',
                   'FOREIGN KEY (granted_by_membership_id) REFERENCES office_membership(id)',
                   'FOREIGN KEY (membership_id, office_id) REFERENCES office_membership(id, office_id)',
                   'PRIMARY KEY (id)']
     FROM pg_constraint
     WHERE conrelid = to_regclass('public.office_co_owner') AND contype <> 'n')
AND (SELECT array_agg(pg_get_indexdef(i.indexrelid) ORDER BY pg_get_indexdef(i.indexrelid) COLLATE "C")
           = ARRAY['CREATE INDEX ix_office_co_owner_office_live ON public.office_co_owner USING btree (office_id, id) WHERE ((status)::text <> ''ENDED''::text)',
                   'CREATE UNIQUE INDEX uq_office_co_owner_live ON public.office_co_owner USING btree (membership_id) WHERE ((status)::text <> ''ENDED''::text)']
        AND bool_and(i.indisvalid AND i.indisready)
     FROM pg_index i
     WHERE i.indrelid = to_regclass('public.office_co_owner')
       AND NOT EXISTS (SELECT FROM pg_constraint c WHERE c.conindid = i.indexrelid AND c.conrelid = i.indrelid))
AND NOT EXISTS (
    SELECT FROM pg_trigger WHERE tgrelid = to_regclass('public.office_co_owner') AND NOT tgisinternal
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', ARRAY['SELECT','INSERT','UPDATE']),
        ('sairo_operator_runtime', ARRAY['SELECT','DELETE'])
    ) AS want(role_name, allowed)
    CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER','MAINTAIN']) AS privilege
    WHERE has_table_privilege(want.role_name, to_regclass('public.office_co_owner'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed))
       OR has_table_privilege(want.role_name, to_regclass('public.office_co_owner'), privilege || ' WITH GRANT OPTION')
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.office_co_owner'),
                                       to_regclass('public.office_co_owner_id_seq'))
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.office_co_owner_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.office_co_owner_id_seq'), 'USAGE WITH GRANT OPTION')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.office_co_owner_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.office_co_owner_id_seq'), 'SELECT,UPDATE,USAGE')
AND (SELECT pg_get_indexdef(i.indexrelid)
           = 'CREATE INDEX ix_office_membership_status_history_membership ON public.office_membership_status_history USING btree (membership_id, created_at)'
        AND i.indisvalid AND i.indisready
     FROM pg_index i
     WHERE i.indexrelid = to_regclass('public.ix_office_membership_status_history_membership'))
AND EXISTS (
    SELECT FROM pg_proc p JOIN pg_language l ON l.oid = p.prolang
    WHERE p.oid = to_regprocedure('public.office_co_owner_uninterrupted(bigint,timestamptz)')
      AND l.lanname = 'sql' AND p.prorettype = 'boolean'::regtype AND NOT p.proretset
      AND NOT p.prosecdef AND p.provolatile = 's' AND p.proconfig IS NULL
      AND p.proargnames = ARRAY['member_id', 'since']
      AND btrim(regexp_replace(p.prosrc, '\s+', ' ', 'g'))
          = $b$SELECT NOT EXISTS ( SELECT FROM public.office_membership_status_history h WHERE h.membership_id $b$
            || $b$= member_id AND h.created_at > since AND (h.from_status IS DISTINCT FROM 'APPROVED' OR $b$
            || $b$h.to_status <> 'APPROVED' OR h.reason LIKE 'ROLE\_PROMOTED%' OR h.reason LIKE 'ROLE\_CHANGED%')) $b$
            || $b$AND NOT EXISTS ( SELECT FROM public.office_owner_transfer t WHERE t.to_membership_id = member_id $b$
            || $b$AND t.completed_at > since)$b$
      AND NOT has_function_privilege('public', p.oid, 'EXECUTE')
      AND has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
      AND has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE')
)
AND EXISTS (
    SELECT FROM pg_proc p JOIN pg_language l ON l.oid = p.prolang
    WHERE p.oid = to_regprocedure('public.office_subprocessing_consent_event_guard()')
      AND l.lanname = 'plpgsql' AND NOT p.prosecdef AND p.proconfig IS NULL
      AND btrim(regexp_replace(p.prosrc, '\s+', ' ', 'g'))
          = $b$DECLARE allowed boolean; BEGIN IF TG_OP = 'DELETE' THEN IF $b$
            || $b$current_setting('sairo.privacy_evidence_purge', true) IS DISTINCT FROM 'on' THEN RAISE EXCEPTION $b$
            || $b$USING ERRCODE = '55000', MESSAGE = 'office subprocessing consent event is append-only'; END IF; $b$
            || $b$RETURN OLD; END IF; IF TG_OP <> 'INSERT' THEN RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = $b$
            || $b$'office subprocessing consent event is immutable'; END IF; IF NEW.recorded_role = 'CO_OWNER' $b$
            || $b$THEN SELECT EXISTS ( SELECT FROM public.office_membership m JOIN public.office_co_owner c ON $b$
            || $b$c.membership_id = m.id AND c.office_id = m.office_id WHERE m.id = NEW.recorded_by_membership_id $b$
            || $b$AND m.office_id = NEW.office_id AND m.user_id = NEW.recorded_by_user_id AND m.role = 'AGENT' AND $b$
            || $b$m.status = 'APPROVED' AND c.status = 'ACTIVE' AND c.can_manage_consent AND $b$
            || $b$public.office_co_owner_uninterrupted(c.membership_id, c.granted_at)) INTO allowed; ELSE SELECT $b$
            || $b$EXISTS ( SELECT FROM public.office_membership m WHERE m.id = NEW.recorded_by_membership_id AND $b$
            || $b$m.office_id = NEW.office_id AND m.user_id = NEW.recorded_by_user_id AND m.role = 'OWNER' AND $b$
            || $b$m.status = 'APPROVED') INTO allowed; END IF; IF NOT allowed THEN RAISE EXCEPTION USING ERRCODE = $b$
            || $b$'23514', MESSAGE = 'office subprocessing consent must be recorded by an approved owner of the $b$
            || $b$office'; END IF; RETURN NEW; END;$b$
)
AND (SELECT array_agg(t.tgenabled::text || ':' || replace(pg_get_triggerdef(t.oid), 'EXECUTE FUNCTION public.', 'EXECUTE FUNCTION '))
           IN (ARRAY['O:' || guard.definition], ARRAY['A:' || guard.definition])
     FROM pg_trigger t
     CROSS JOIN (VALUES ('CREATE TRIGGER trg_office_subprocessing_consent_event_guard BEFORE INSERT OR DELETE OR UPDATE'
                         || ' ON public.office_subprocessing_consent_event FOR EACH ROW'
                         || ' EXECUTE FUNCTION office_subprocessing_consent_event_guard()')) AS guard(definition)
     WHERE t.tgrelid = to_regclass('public.office_subprocessing_consent_event') AND NOT t.tgisinternal
     GROUP BY guard.definition)
AND EXISTS (
    SELECT FROM pg_constraint
    WHERE conrelid = to_regclass('public.office_subprocessing_consent_event') AND contype = 'c'
      AND conname = 'office_subprocessing_consent_event_recorded_role_check'
      AND replace(pg_get_constraintdef(oid), ' NOT VALID', '')
          = 'CHECK (((recorded_role)::text = ANY ((ARRAY[''OWNER''::character varying, ''CO_OWNER''::character varying])::text[])))'
);
