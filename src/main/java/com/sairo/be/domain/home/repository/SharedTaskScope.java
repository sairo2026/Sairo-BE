package com.sairo.be.domain.home.repository;

import com.sairo.be.global.support.WorkAssignmentEvents;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 현재 공유 중인 수동 업무만 제한한다. 대표와 본인 담당만 보는 제한 권한 직원은 기존 범위를 쓴다. */
public final class SharedTaskScope {

  private SharedTaskScope() {}

  // 명시 배정과 원래 담당은 현재 담당자와 일치하는 최신 이력만 인정한다.
  // 반납을 요청했다는 사실 자체는 공유 해제 이후의 열람 근거가 아니다.
  private static final String VISIBLE =
      """
       AND (t.source_type <> 'MANUAL' OR t.assignee_membership_id = :taskViewer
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
                AND e.action IN %s
              ORDER BY e.id DESC LIMIT 1) IS TRUE)
      """
          .formatted(WorkAssignmentEvents.ASSIGNMENT_ACTIONS);

  public static String condition(Long viewer) {
    return viewer == null ? "" : VISIBLE;
  }

  /** 변경 경로는 대상 업무 행을 먼저 잠근 뒤 현재 공유 상태를 다시 읽는다. */
  public static boolean denied(JdbcClient jdbc, long office, long task, long viewer) {
    return jdbc.sql(
            "SELECT NOT EXISTS (SELECT FROM task t WHERE t.office_id = :office AND t.id = :id"
                + VISIBLE
                + ")")
        .param("office", office)
        .param("id", task)
        .param("taskViewer", viewer)
        .query(Boolean.class)
        .single();
  }
}
