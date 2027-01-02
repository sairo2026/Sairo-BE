\set ON_ERROR_STOP on
SET statement_timeout = 0;
CREATE TABLE perf_task_size AS
SELECT s.office_id, s.first_member_id, s.first_customer_id, s.n_cust, v.n AS tasks, v.shared,
    false AS large
FROM (SELECT p.*, row_number() OVER (ORDER BY office_id) AS rn
      FROM perf_seed_office p WHERE kind = 'MID') s
JOIN (VALUES (1, 10000, false), (2, 10000, true), (3, 50000, false), (4, 50000, true),
             (5, 100000, false), (6, 100000, true), (7, 500000, false)
     ) AS v(rn, n, shared) USING (rn);

DELETE FROM task WHERE office_id IN (SELECT office_id FROM perf_task_size);

INSERT INTO task (office_id, title, assignee_membership_id, due_date, related_customer_id,
    status, created_at, updated_at)
SELECT s.office_id, '가상 업무 ' || g,
    s.first_member_id + CASE WHEN g % (s.tasks / 20) = 0 THEN 3
        ELSE (ARRAY[0, 1, 2, 4, 5])[1 + g / 10 % 5] END,
    current_date - 30 + (g * 7 % 90), s.first_customer_id + (g % s.n_cust),
    CASE WHEN g / 3 % 100 < 40 THEN 'TODO' WHEN g / 3 % 100 < 95 THEN 'DONE' ELSE 'CANCELLED' END,
    now() - (g % 120) * interval '1 day', now() - (g % 120) * interval '1 day'
FROM perf_task_size s CROSS JOIN LATERAL generate_series(1, s.tasks) g
ORDER BY g, s.office_id;

INSERT INTO work_assignment_event (office_id, target_type, target_id, action,
    from_membership_id, to_membership_id, actor_membership_id, created_at)
SELECT t.office_id, 'TASK', t.id, 'CLAIM', NULL, t.assignee_membership_id,
    t.assignee_membership_id, t.created_at
FROM task t JOIN perf_task_size s USING (office_id)
WHERE substr(t.title, 7)::int % 10 IN (0, 1, 9) ORDER BY t.id;

INSERT INTO work_assignment_event (office_id, target_type, target_id, action,
    from_membership_id, to_membership_id, actor_membership_id, created_at)
SELECT t.office_id, 'TASK', t.id, 'ASSIGN', NULL, t.assignee_membership_id,
    s.first_member_id + CASE WHEN t.assignee_membership_id = s.first_member_id THEN 1 ELSE 0 END,
    t.created_at
FROM task t JOIN perf_task_size s USING (office_id)
WHERE substr(t.title, 7)::int % 10 IN (0, 1, 2) ORDER BY t.id;

INSERT INTO work_share (office_id, target_type, target_id, membership_id,
    shared_by_membership_id, created_at)
SELECT t.office_id, 'TASK', t.id, s.first_member_id + (t.id + k) % 3, t.assignee_membership_id,
    t.created_at
FROM task t JOIN perf_task_size s USING (office_id) CROSS JOIN generate_series(1, 2) k
WHERE s.shared AND substr(t.title, 7)::int % 10 IN (3, 4, 5, 6) ORDER BY t.id, k;

INSERT INTO work_assignment_event (office_id, target_type, target_id, action,
    to_membership_id, actor_membership_id, created_at)
SELECT w.office_id, 'TASK', w.target_id, 'SHARE', w.membership_id, w.shared_by_membership_id,
    w.created_at
FROM work_share w WHERE w.target_type = 'TASK' ORDER BY w.target_id, w.membership_id;

INSERT INTO perf_task_size
SELECT office_id, first_member_id, first_customer_id, n_cust, (n_cust / 2)::int, true, true
FROM perf_seed_office WHERE kind = 'LARGE';

INSERT INTO work_assignment_event (office_id, target_type, target_id, action,
    from_membership_id, to_membership_id, actor_membership_id, created_at)
SELECT t.office_id, 'TASK', t.id, 'CLAIM', NULL, t.assignee_membership_id,
    t.assignee_membership_id, t.created_at
FROM task t JOIN perf_task_size s USING (office_id)
WHERE s.large AND t.id % 10 IN (0, 1, 5) ORDER BY t.id;

INSERT INTO work_assignment_event (office_id, target_type, target_id, action,
    from_membership_id, to_membership_id, actor_membership_id, created_at)
SELECT t.office_id, 'TASK', t.id, 'ASSIGN', NULL, t.assignee_membership_id,
    s.first_member_id + CASE WHEN t.assignee_membership_id = s.first_member_id THEN 1 ELSE 0 END,
    t.created_at
FROM task t JOIN perf_task_size s USING (office_id)
WHERE s.large AND t.id % 10 IN (0, 1, 2) ORDER BY t.id;

INSERT INTO work_share (office_id, target_type, target_id, membership_id,
    shared_by_membership_id, created_at)
SELECT t.office_id, 'TASK', t.id,
    s.first_member_id + (t.assignee_membership_id - s.first_member_id + k) % 6,
    t.assignee_membership_id, t.created_at
FROM task t JOIN perf_task_size s USING (office_id) CROSS JOIN generate_series(1, 2) k
WHERE s.large AND t.id % 10 IN (3, 4) ORDER BY t.id, k;

INSERT INTO work_assignment_event (office_id, target_type, target_id, action,
    to_membership_id, actor_membership_id, created_at)
SELECT w.office_id, 'TASK', w.target_id, 'SHARE', w.membership_id, w.shared_by_membership_id,
    w.created_at
FROM work_share w JOIN perf_task_size s USING (office_id)
WHERE s.large AND w.target_type = 'TASK' ORDER BY w.target_id, w.membership_id;

SELECT s.office_id, s.tasks, s.shared, count(t.id) AS made,
    count(t.id) FILTER (WHERE t.status = 'TODO') AS todo,
    (SELECT count(DISTINCT target_id) FROM work_share w
      WHERE w.office_id = s.office_id AND w.target_type = 'TASK') AS shared_tasks,
    (SELECT count(*) FROM work_assignment_event e
      WHERE e.office_id = s.office_id AND e.target_type = 'TASK') AS events
FROM perf_task_size s JOIN task t USING (office_id)
GROUP BY s.office_id, s.tasks, s.shared ORDER BY s.tasks, s.shared;
