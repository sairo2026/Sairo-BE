SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM pg_proc p JOIN pg_trigger t ON t.tgfoid = p.oid
     WHERE p.oid = to_regprocedure('public.billing_guard_launch_paid_promotion_benefit()')
       AND t.tgrelid = to_regclass('public.billing_launch_paid_promotion_benefit')
       AND t.tgname = 'billing_guard_launch_paid_promotion_benefit'
       AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A')
       AND t.tgtype = 31 AND t.tgqual IS NULL AND cardinality(t.tgattr) = 0 AND t.tgnargs = 0
       AND NOT p.prosecdef
       AND md5(btrim(regexp_replace(p.prosrc, '\s+', ' ', 'g'))) = 'e250a2ef12407dca62c4e75f461db68d'
);
