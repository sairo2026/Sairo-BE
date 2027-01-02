\set ON_ERROR_STOP on
INSERT INTO office (name, entity_type, registration_authority, real_estate_license_number,
    business_registration_number, representative_name, representative_phone, address)
SELECT '가상 ' || g, 'INDIVIDUAL', '가상', 'T-' || g, lpad(g::text, 10, '0'), '가상', '010-0000-0000', '가상'
FROM generate_series(1, 20) g;
WITH u AS (
    INSERT INTO app_user (kakao_provider_key, name)
    SELECT 'seed-' || g, '가상' FROM generate_series(1, 60) g RETURNING id
)
INSERT INTO office_membership (office_id, user_id, role, status, approved_at)
SELECT o.id, u.id, CASE WHEN u.n % 3 = 0 THEN 'OWNER' ELSE 'AGENT' END, 'APPROVED', now()
FROM (SELECT id, row_number() OVER (ORDER BY id) - 1 AS n FROM u) u
JOIN (SELECT id, row_number() OVER (ORDER BY id) - 1 AS n FROM office) o ON o.n = u.n / 3;
CREATE TABLE bench_office AS
SELECT row_number() OVER (ORDER BY office_id) AS n, office_id,
    min(id) FILTER (WHERE role = 'OWNER') AS owner, min(id) FILTER (WHERE role = 'AGENT') AS agent
FROM office_membership GROUP BY office_id;
INSERT INTO task (office_id, title, assignee_membership_id, due_date)
SELECT office_id, '가상 업무 ' || g, CASE WHEN g % 2 = 0 THEN owner ELSE agent END,
    current_date - 30 + g % 90
FROM generate_series(1, 10000) g CROSS JOIN bench_office ORDER BY g, office_id;
VACUUM (ANALYZE);
