package com.sairo.be.domain.home.repository;

import com.sairo.be.global.port.MemberWorkHandover;
import com.sairo.be.global.support.WorkAssignmentEvents;
import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 끝나지 않은 업무의 담당자를 넘긴다. 완료·취소 업무는 과거 기록이라 그대로 둔다. */
@Profile("!migrate")
@Repository
public class JdbcTaskWorkHandover implements MemberWorkHandover {

  private final JdbcClient jdbcClient;

  public JdbcTaskWorkHandover(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  @Override
  public WorkKind kind() {
    return WorkKind.TASK;
  }

  @Override
  public long countOpen(Long officeId, Long membershipId) {
    return jdbcClient
        .sql(
            "SELECT count(*) FROM task WHERE office_id = :office AND assignee_membership_id ="
                + " :member"
                + " AND status = 'TODO'")
        .param("office", officeId)
        .param("member", membershipId)
        .query(Long.class)
        .single();
  }

  @Override
  public int handOver(Long officeId, Long fromMembershipId, Long toMembershipId, Instant now) {
    return jdbcClient
        .sql(
            "WITH moved AS (UPDATE task SET assignee_membership_id = :to, updated_at = :now,"
                + " version = version + 1 WHERE office_id = :office AND assignee_membership_id ="
                + " :from AND status = 'TODO' RETURNING id), closed AS (DELETE FROM open_task WHERE"
                + " task_id IN (SELECT id FROM moved)) SELECT count(*) FROM moved")
        .param("to", toMembershipId)
        .param("now", Timestamp.from(now))
        .param("office", officeId)
        .param("from", fromMembershipId)
        .query(Integer.class)
        .single();
  }

  @Override
  public int handOverDesignated(
      Long officeId,
      Long fromMembershipId,
      Long toMembershipId,
      Long actorMembershipId,
      Instant now) {
    return jdbcClient
        .sql(
            "WITH moved AS (UPDATE task SET assignee_membership_id = :to, updated_at = :now,"
                + " version = version + 1"
                + " WHERE office_id = :office AND assignee_membership_id = :from AND status ="
                + " 'TODO' AND source_type = 'MANUAL'"
                + " RETURNING id), closed AS (DELETE FROM open_task WHERE task_id IN (SELECT id"
                + " FROM"
                + " moved)) INSERT INTO work_assignment_event (office_id, target_type,"
                + " target_id, action, from_membership_id, to_membership_id, origin_membership_id,"
                + " actor_membership_id, created_at) SELECT :office, 'TASK', moved.id, 'HANDOVER',"
                + " :from, :to, COALESCE((SELECT prev.origin_membership_id FROM (SELECT"
                + " e.origin_membership_id, e.to_membership_id FROM work_assignment_event e WHERE"
                + " e.office_id = :office AND e.target_type = 'TASK' AND e.target_id = moved.id"
                + " AND e.action IN "
                + WorkAssignmentEvents.ASSIGNMENT_ACTIONS
                + " ORDER BY e.id DESC LIMIT 1) prev WHERE prev.to_membership_id = :from), :from),"
                + " :actor, :now FROM moved")
        .param("to", toMembershipId)
        .param("from", fromMembershipId)
        .param("actor", actorMembershipId)
        .param("now", Timestamp.from(now))
        .param("office", officeId)
        .update();
  }
}
