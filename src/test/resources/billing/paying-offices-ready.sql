WITH target AS (
    SELECT left(md5(c.id::text), 6) AS mark, c.confirmed_at, c.member_limit, s.id AS subscription_id, s.office_id,
           s.current_period_end, b.free_period_ends_at,
           (SELECT count(*) FROM office_membership m WHERE m.office_id = s.office_id AND m.role = 'OWNER' AND m.status = 'APPROVED') AS owners,
           (SELECT m.user_id FROM office_membership m WHERE m.office_id = s.office_id AND m.role = 'OWNER' AND m.status = 'APPROVED' ORDER BY m.id LIMIT 1) AS owner_id
      FROM billing_launch_paid_promotion_benefit b
      JOIN billing_flat_rate_contract c ON c.id = b.contract_id
      JOIN subscription s ON s.id = b.subscription_id
     WHERE s.status = 'ACTIVE' AND NOT billing_internal_test_office(s.office_id)
), in_force AS (
    SELECT DISTINCT ON (t.terms_code) t.terms_code, t.terms_version, t.display_context, t.reconsent_required
      FROM terms_catalog t WHERE t.effective_at <= now() ORDER BY t.terms_code, t.effective_at DESC, t.terms_version DESC
), before_tos_12 AS (
    SELECT t.terms_code, t.terms_version, t.reconsent_required
      FROM terms_catalog t
     WHERE t.terms_code = 'TOS' AND t.terms_version <> '1.2' AND t.effective_at <= now()
       AND EXISTS (SELECT FROM in_force f WHERE f.terms_code = 'TOS' AND f.terms_version = '1.2' AND f.display_context = 'SIGNUP')
     ORDER BY t.effective_at DESC LIMIT 1
), needed AS (
    SELECT terms_code, terms_version, terms_code = 'TOS' AND terms_version = '1.2' AS depends_on_switch
      FROM in_force WHERE display_context = 'SIGNUP' AND reconsent_required
    UNION ALL
    SELECT terms_code, terms_version, true FROM before_tos_12 WHERE reconsent_required
), pending AS (
    SELECT t.office_id, bool_or(NOT n.depends_on_switch) AS certain
      FROM target t CROSS JOIN needed n
      LEFT JOIN LATERAL (SELECT a.terms_version, a.agreed FROM terms_agreement a
                          WHERE a.user_id = t.owner_id AND a.terms_code = n.terms_code ORDER BY a.id DESC LIMIT 1) a ON true
     WHERE a.terms_version IS NULL
        OR (a.agreed AND a.terms_version <> n.terms_version AND NOT (n.depends_on_switch AND a.terms_version = '1.2'))
     GROUP BY t.office_id
), checks AS (
    SELECT t.confirmed_at, t.mark, v.no, v.item, v.result
      FROM target t
      LEFT JOIN pending p ON p.office_id = t.office_id
      CROSS JOIN LATERAL (VALUES
        (1, '개별 개방이 열려 있음', CASE WHEN billing_live_office_open(t.office_id) THEN '통과' ELSE '멈춤' END),
        (2, '계약이 살아 있고 무료 기간이 남음', CASE WHEN billing_launch_paid_promotion_open(t.office_id)
              AND t.current_period_end = t.free_period_ends_at AND t.free_period_ends_at > now() THEN '통과' ELSE '멈춤' END),
        (3, '결제 카드가 있음', CASE WHEN EXISTS (SELECT FROM billing_customer k WHERE k.office_id = t.office_id
              AND k.billing_key_encrypted IS NOT NULL AND k.billing_key_registered_at IS NOT NULL
              AND k.billing_key_pg_environment = 'LIVE') THEN '통과' ELSE '멈춤' END),
        (4, '대표가 한 명이고 이메일을 인증함', CASE WHEN t.owners = 1 AND EXISTS (SELECT FROM app_user u WHERE u.id = t.owner_id
              AND u.account_status = 'ACTIVE' AND u.email IS NOT NULL AND u.email_verified_at IS NOT NULL) THEN '통과' ELSE '멈춤' END),
        (5, '구성원 수가 한도 안에 있음', CASE WHEN (SELECT count(*) FROM office_membership m JOIN app_user u ON u.id = m.user_id
              WHERE m.office_id = t.office_id AND m.status = 'APPROVED' AND u.account_status = 'ACTIVE') <= t.member_limit THEN '통과' ELSE '멈춤' END),
        (6, '해지 예약이 없음', CASE WHEN NOT EXISTS (SELECT FROM subscription_cancellation x
              WHERE x.subscription_id = t.subscription_id AND x.revoked_at IS NULL) THEN '통과' ELSE '멈춤' END),
        (7, '다시 동의할 약관이 없음', CASE WHEN p.office_id IS NULL THEN '통과' WHEN p.certain THEN '멈춤' ELSE '확인' END),
        (8, '무료 기간이 끝나기 전에 재동의 약관이 새로 시행되지 않음', CASE WHEN NOT EXISTS (SELECT FROM terms_catalog n
              WHERE n.display_context = 'SIGNUP' AND n.reconsent_required AND n.effective_at > now()
                AND n.effective_at < t.free_period_ends_at) THEN '통과' ELSE '확인' END)
      ) AS v(no, item, result)
)
SELECT mark, no, item, result FROM (
    SELECT NULL::timestamptz AS confirmed_at, '전체' AS mark, 0 AS no, '결제한 사무소가 두 곳임' AS item,
           CASE WHEN (SELECT count(*) FROM target) = 2 THEN '통과' ELSE '멈춤' END AS result
    UNION ALL
    SELECT confirmed_at, mark, no, item, result FROM checks
) r ORDER BY confirmed_at NULLS FIRST, mark, no;
SELECT 'end reached', now();
