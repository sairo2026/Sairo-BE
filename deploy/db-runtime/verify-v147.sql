SELECT EXISTS (
    SELECT FROM pg_proc p JOIN pg_trigger t ON t.tgfoid = p.oid
     WHERE p.oid = to_regprocedure('public.billing_guard_launch_paid_promotion_benefit()')
       AND t.tgrelid = to_regclass('public.billing_launch_paid_promotion_benefit')
       AND t.tgname = 'billing_guard_launch_paid_promotion_benefit'
       AND t.tgenabled IN ('O', 'A')
       AND NOT p.prosecdef
       AND position('i.paid_at = NEW.paid_period_starts_at' in p.prosrc) > 0
       AND position('i.billing_period_end = NEW.paid_period_ends_at' in p.prosrc) > 0
       AND position('i.paid_at <= NEW.recorded_at' in p.prosrc) > 0
);
