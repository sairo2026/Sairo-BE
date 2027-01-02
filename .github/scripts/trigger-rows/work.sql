CREATE PROCEDURE bench_rows(p_kind text, p_rows integer, p_office bigint) LANGUAGE plpgsql AS $$
DECLARE
    o record;
    made bigint;
    ids bigint[];
BEGIN
    SELECT * INTO STRICT o FROM bench_office WHERE n = p_office;
    IF p_kind = 'insert' THEN
        FOR i IN 1..p_rows LOOP
            INSERT INTO task (office_id, title, assignee_membership_id, due_date)
            VALUES (o.office_id, '가상 업무', o.agent, current_date);
        END LOOP;
    ELSIF p_kind = 'assign' THEN
        SELECT array_agg(id) INTO ids FROM (
            SELECT id FROM task WHERE office_id = o.office_id AND assignee_membership_id = o.agent
            ORDER BY id LIMIT p_rows) t;
        FOREACH made IN ARRAY ids LOOP
            UPDATE task SET assignee_membership_id = o.owner, version = version + 1 WHERE id = made;
            INSERT INTO work_assignment_event (office_id, target_type, target_id, action,
                from_membership_id, to_membership_id, origin_membership_id, actor_membership_id,
                created_at)
            VALUES (o.office_id, 'TASK', made, 'ASSIGN', o.agent, o.owner, o.agent, o.agent, now());
        END LOOP;
    ELSIF p_kind = 'share' THEN
        FOR made IN SELECT id FROM task WHERE office_id = o.office_id ORDER BY id LIMIT p_rows LOOP
            INSERT INTO work_share (office_id, target_type, target_id, membership_id,
                shared_by_membership_id, created_at)
            VALUES (o.office_id, 'TASK', made, o.agent, o.owner, now()) ON CONFLICT DO NOTHING;
        END LOOP;
    ELSIF p_kind = 'insert-once' THEN
        INSERT INTO task (office_id, title, assignee_membership_id, due_date)
        SELECT o.office_id, '가상 업무', o.agent, current_date FROM generate_series(1, p_rows);
    ELSIF p_kind = 'handover-once' THEN
        WITH moved AS (
            UPDATE task SET assignee_membership_id = o.owner, version = version + 1
            WHERE id IN (SELECT id FROM task WHERE office_id = o.office_id
                         AND assignee_membership_id = o.agent ORDER BY id LIMIT p_rows)
            RETURNING id
        )
        INSERT INTO work_assignment_event (office_id, target_type, target_id, action,
            from_membership_id, to_membership_id, origin_membership_id, actor_membership_id,
            created_at)
        SELECT o.office_id, 'TASK', id, 'HANDOVER', o.agent, o.owner, o.agent, o.agent, now()
        FROM moved;
    ELSE
        RAISE EXCEPTION 'unknown kind';
    END IF;
END;
$$;
