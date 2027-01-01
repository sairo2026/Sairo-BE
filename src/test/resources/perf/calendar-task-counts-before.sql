    (WITH work_share AS NOT MATERIALIZED (
       SELECT office_id, target_type, target_id, membership_id, shared_by_membership_id
       FROM work_share WHERE office_id = :office
     ), task_sharing AS MATERIALIZED (
       SELECT FROM work_share WHERE target_type = 'TASK'
       ORDER BY membership_id LIMIT 1
     )
     SELECT t.due_date AS day, 0::bigint AS visit_count, count(*) AS task_count FROM task t WHERE t.office_id = :office AND t.status = 'TODO' AND t.due_date BETWEEN :tasksFrom AND :tasksTo AND NOT EXISTS (SELECT FROM task_sharing)
     GROUP BY t.due_date
     UNION ALL
     SELECT t.due_date AS day, 0::bigint AS visit_count, count(*) AS task_count FROM task t WHERE t.office_id = :office AND t.status = 'TODO' AND t.due_date BETWEEN :tasksFrom AND :tasksTo AND EXISTS (SELECT FROM task_sharing)        AND (t.source_type <> 'MANUAL' OR t.assignee_membership_id = :taskViewer
         OR NOT EXISTS (
           SELECT FROM work_share s WHERE s.office_id = t.office_id
             AND s.target_type = 'TASK' AND s.target_id = t.id)
         OR EXISTS (
           SELECT FROM work_share s WHERE s.office_id = t.office_id
             AND s.target_type = 'TASK' AND s.target_id = t.id
             AND (s.membership_id = :taskViewer OR s.shared_by_membership_id = :taskViewer))
         OR (SELECT e.to_membership_id = t.assignee_membership_id
                    AND (e.origin_membership_id = :taskViewer
                      OR (e.action IN ('ASSIGN','HANDOVER') AND e.actor_membership_id = :taskViewer))
               FROM work_assignment_event e
              WHERE e.office_id = t.office_id AND e.target_type = 'TASK' AND e.target_id = t.id
                AND e.action IN ('ASSIGN','HANDOVER','RECALL','CLAIM')
              ORDER BY e.id DESC LIMIT 1) IS TRUE)
      
     GROUP BY t.due_date)
    