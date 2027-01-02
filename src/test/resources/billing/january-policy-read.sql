WITH expected AS (
    SELECT 'LAUNCH_PAID_DEC_2026' AS program, timestamptz '2027-02-01 00:00+09' AS closes_at
), revision AS (
    SELECT r.*, r.program_code = e.program AS served, r.approved_at IS NOT NULL AS approved,
           concat_ws(', ',
             CASE WHEN r.program_code <> e.program THEN '프로그램 이름' END,
             CASE WHEN r.action NOT IN ('SCHEDULE', 'REVISE') THEN '동작' END,
             CASE WHEN r.first_payment_discount_percent <> 50 THEN '할인율' END,
             CASE WHEN r.free_months_after_first_payment <> 1 THEN '무료 개월' END,
             CASE WHEN NOT r.eligible_plan_codes @> ARRAY['PERSONAL', 'PRO', 'BUSINESS'] THEN '요금제' END,
             CASE WHEN r.application_ends_at <> e.closes_at THEN '신청 끝' END,
             CASE WHEN r.capacity IS NOT NULL THEN '정원' END,
             CASE WHEN r.first_payment_deadline_at IS NOT NULL THEN '첫 결제 기한' END,
             CASE WHEN NOT r.exclude_special_targets THEN '특별 대상 제외' END,
             CASE WHEN NOT r.public_visible THEN '공개 표시' END) AS differs,
           EXISTS (SELECT FROM billing_launch_paid_promotion_policy_revision x
                    WHERE x.program_code = r.program_code AND x.effective_at = r.effective_at
                      AND x.approved_at IS NOT NULL AND x.id <> r.id) AS same_time
      FROM billing_launch_paid_promotion_policy_revision r CROSS JOIN expected e
), at_time AS (
    SELECT t.name, t.at, r.id, r.differs,
           r.id IS NOT NULL AND r.action NOT IN ('PAUSE', 'END')
             AND t.at >= r.application_starts_at AND t.at < r.application_ends_at AS open
      FROM expected e
      CROSS JOIN LATERAL (VALUES ('지금', now()), ('마지막 1초', e.closes_at - interval '1 second'), ('끝난 시각', e.closes_at)) AS t(name, at)
      LEFT JOIN revision r ON r.id = billing_launch_paid_promotion_effective_revision(e.program, t.at)
), draft AS (
    SELECT count(*) AS n, count(*) FILTER (WHERE differs = '' AND NOT same_time) AS good,
           count(*) FILTER (WHERE effective_at > now() OR application_starts_at > now()) AS later,
           string_agg('개정 ' || id || ' 다른 점: ' || coalesce(nullif(concat_ws(', ', nullif(differs, ''),
               CASE WHEN same_time THEN '효력 시각이 승인된 개정과 같음' END), ''), '없음'), ' / ' ORDER BY id) AS detail
      FROM revision WHERE NOT approved
), paying AS (
    SELECT c.id, c.confirmed_at, c.plan_code, c.monthly_amount_won, b.first_payment_amount_won, b.free_period_ends_at,
           c.promotion_first_amount_won = c.monthly_amount_won / 2 AND b.first_payment_amount_won = c.promotion_first_amount_won
             AND b.normal_monthly_amount_won = c.monthly_amount_won AND c.promotion_free_months = b.free_months
             AND s.status = 'ACTIVE' AND s.current_period_end = b.free_period_ends_at
             AND billing_launch_paid_promotion_open(c.office_id) AND billing_live_office_open(c.office_id)
             AND (SELECT count(*) FROM billing_invoice i WHERE i.office_id = c.office_id) = 1 AS kept,
           md5(concat_ws('|', to_jsonb(c)::text, to_jsonb(b)::text, (to_jsonb(s) - 'updated_at' - 'version')::text,
             (SELECT string_agg((to_jsonb(i) - 'service_period_end')::text, ',' ORDER BY i.id) FROM billing_invoice i WHERE i.office_id = c.office_id),
             (SELECT string_agg(to_jsonb(p)::text, ',' ORDER BY p.id) FROM billing_flat_rate_paid_consent p WHERE p.contract_id = c.id),
             (SELECT string_agg(to_jsonb(p)::text, ',' ORDER BY p.id) FROM subscription_purchase_consent p WHERE p.subscription_id = s.id),
             (SELECT string_agg(to_jsonb(x)::text, ',' ORDER BY x.id) FROM subscription_cancellation x WHERE x.subscription_id = s.id))) AS print
      FROM billing_launch_paid_promotion_benefit b
      JOIN billing_flat_rate_contract c ON c.id = b.contract_id
      JOIN subscription s ON s.id = b.subscription_id
     WHERE s.status <> 'ENDED' AND b.free_months = 3 AND NOT billing_internal_test_office(c.office_id)
), paying_all AS (
    SELECT count(*) AS n, coalesce(bool_and(kept), false) AS ok,
           left(md5(coalesce(string_agg(print, ',' ORDER BY confirmed_at, id), '')), 12) AS print
      FROM paying
), prices AS (
    SELECT count(*) AS n, string_agg(p.plan_code || ' ' || p.displayed_monthly_amount_won || '/'
               || p.displayed_monthly_amount_won * 50 / 100, ', ' ORDER BY p.member_limit) AS detail
      FROM billing_seat_plan s
      JOIN LATERAL (SELECT * FROM billing_flat_rate_price_version v WHERE v.plan_code = s.code AND v.effective_at <= now()
                     ORDER BY v.effective_at DESC, v.revision DESC LIMIT 1) p ON true
      JOIN LATERAL (SELECT * FROM terms_catalog t WHERE t.terms_code = 'SUBSCRIPTION_PURCHASE' AND t.effective_at <= now()
                     ORDER BY t.effective_at DESC, t.terms_version DESC LIMIT 1) t
        ON t.terms_version = p.terms_version AND t.content_hash = p.terms_content_hash
     WHERE p.vat_included
       AND (p.plan_code, p.displayed_monthly_amount_won) IN (('PERSONAL', 39000), ('PRO', 59000), ('BUSINESS', 79000))
), opening AS (
    SELECT count(*) AS n, left(md5(coalesce(string_agg(o.id::text, ',' ORDER BY o.id), '')), 12) AS print
      FROM office o WHERE billing_live_office_open(o.id)
), one_month AS (
    SELECT count(*) AS n FROM billing_flat_rate_contract
     WHERE kind = 'LAUNCH_PAID_PROMOTION' AND promotion_free_months = 1
), trial AS (
    SELECT count(*) FILTER (WHERE t.status IN ('SCHEDULED', 'ACTIVE') AND t.starts_at < e.closes_at AND t.ends_at > now()) AS blocking,
           count(*) FILTER (WHERE t.status = 'REVIEW') AS waiting,
           count(*) FILTER (WHERE t.status IN ('SCHEDULED', 'ACTIVE') AND t.starts_at >= e.closes_at) AS later
      FROM trial_event t CROSS JOIN expected e WHERE t.audience = 'GENERAL'
), result AS (
    SELECT 1 AS no, '승인을 기다리는 1월 제안이 하나이고 조건이 맞음' AS item,
           CASE WHEN n <> 1 OR good <> 1 THEN '멈춤' WHEN later > 0 THEN '확인' ELSE '통과' END AS before_approval,
           CASE WHEN n = 0 THEN '통과' ELSE '확인' END AS after_approval,
           n || '개' || coalesce(', ' || detail, '') || CASE WHEN later > 0 THEN ', 시작 시각이 아직 안 됨' ELSE '' END AS detail
      FROM draft
    UNION ALL
    SELECT 2, '지금 유효한 개정과 신청 받는 중 여부',
           CASE WHEN open THEN '멈춤' ELSE '통과' END,
           CASE WHEN open AND differs = '' THEN '통과' ELSE '멈춤' END,
           '개정 ' || coalesce(id::text, '없음') || CASE WHEN open THEN ', 신청 받는 중' ELSE ', 신청 안 받음' END
             || coalesce(', 다른 점: ' || nullif(differs, ''), '')
      FROM at_time WHERE name = '지금'
    UNION ALL
    SELECT 3, '마지막 1초까지 받고 2월 1일 0시에 닫힘', '해당 없음',
           CASE WHEN bool_and(CASE name WHEN '마지막 1초' THEN open AND differs = '' WHEN '끝난 시각' THEN NOT open ELSE true END)
                THEN '통과' ELSE '멈춤' END,
           string_agg(name || ' ' || CASE WHEN open THEN '받음' ELSE '안 받음' END, ', ' ORDER BY at)
      FROM at_time
    UNION ALL
    SELECT 4, '서버가 읽지 않는 프로그램 이름의 개정이 없음', v.verdict, v.verdict, v.n || '개'
      FROM (SELECT count(*) AS n, CASE WHEN count(*) = 0 THEN '통과' ELSE '멈춤' END AS verdict FROM revision WHERE NOT served) v
    UNION ALL
    SELECT 5, '1월에 걸친 일반 무료 체험이 승인되지 않음', v.verdict, v.verdict,
           '승인 ' || blocking || '개, 승인 대기 ' || waiting || '개, 2월 이후 예약 ' || later || '개'
      FROM trial CROSS JOIN LATERAL (SELECT CASE WHEN blocking = 0 THEN '통과' ELSE '멈춤' END AS verdict) v
    UNION ALL
    SELECT 6, '정상가 39,000/59,000/79,000원과 첫 결제 절반 금액', v.verdict, v.verdict, coalesce(detail, '없음')
      FROM prices CROSS JOIN LATERAL (SELECT CASE WHEN n = 3 THEN '통과' ELSE '멈춤' END AS verdict) v
    UNION ALL
    SELECT 7, '무료 1개월 계약 수', CASE WHEN n = 0 THEN '통과' ELSE '멈춤' END, CASE WHEN n = 0 THEN '통과' ELSE '확인' END, n || '건'
      FROM one_month
    UNION ALL
    SELECT 8, '사무소별 개방(앞뒤가 같아야 함)', '견줌', '견줌', n || '곳, 지문 ' || print FROM opening
    UNION ALL
    SELECT 9, '무료 3개월로 결제한 곳의 계약과 혜택이 그대로임(앞뒤 지문이 같아야 함)', v.verdict, v.verdict, n || '곳, 지문 ' || print
      FROM paying_all CROSS JOIN LATERAL (SELECT CASE WHEN ok THEN '통과' ELSE '멈춤' END AS verdict) v
    UNION ALL
    SELECT 9 + row_number() OVER (ORDER BY confirmed_at, id), '결제한 곳 ' || left(md5(id::text), 6) || '의 금액과 다음 청구(앞뒤가 같아야 함)',
           '견줌', '견줌',
           plan_code || ', 첫 결제 ' || first_payment_amount_won || '원, 다음 '
             || to_char(free_period_ends_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI') || ' ' || monthly_amount_won || '원(다시 동의해야 청구)'
      FROM paying
)
SELECT no, item, before_approval, after_approval, detail FROM result ORDER BY no;
SELECT '개정 ' || id, CASE WHEN approved_at IS NULL THEN '승인 대기' ELSE '승인됨' END, program_code, action,
       to_char(effective_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI:SS') AS effective,
       to_char(approved_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI:SS') AS approved,
       to_char(application_starts_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI') AS opens,
       to_char(application_ends_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI') AS closes,
       first_payment_discount_percent || '%', '무료 ' || free_months_after_first_payment || '개월', array_to_string(eligible_plan_codes, '/'),
       coalesce('정원 ' || capacity, '정원 없음'), coalesce('기한 ' || first_payment_deadline_at, '기한 없음'),
       public_visible, public_title, public_description
  FROM billing_launch_paid_promotion_policy_revision ORDER BY id;
SELECT 'end reached', now();
