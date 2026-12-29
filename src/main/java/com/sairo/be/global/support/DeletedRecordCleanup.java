package com.sairo.be.global.support;

import org.springframework.jdbc.core.simple.JdbcClient;

public final class DeletedRecordCleanup {

  private DeletedRecordCleanup() {}

  public static void beforeDelete(JdbcClient jdbcClient, String targetType, long targetId) {
    String office =
        "(SELECT x.office_id FROM "
            + WorkAssignmentEvents.targetTable(targetType)
            + " x WHERE x.id = :id)";
    run(
        jdbcClient,
        "DELETE FROM recent_record WHERE membership_id IN (SELECT m.id FROM office_membership m"
            + " WHERE m.office_id = "
            + office
            + ") AND target_type = :type AND target_id = :id",
        targetType,
        targetId);
    run(
        jdbcClient,
        "DELETE FROM work_share WHERE office_id = "
            + office
            + " AND target_type = :type AND target_id = :id",
        targetType,
        targetId);
    if ("CUSTOMER".equals(targetType) || "PROPERTY".equals(targetType)) {
      run(
          jdbcClient,
          "DELETE FROM record_change_event WHERE office_id = "
              + office
              + " AND target_type = :type AND target_id = :id",
          targetType,
          targetId);
    }
    run(
        jdbcClient,
        "WITH gone AS (DELETE FROM work_delegation_item i USING work_delegation d WHERE"
            + " d.office_id = "
            + office
            + " AND i.delegation_id = d.id AND i.target_type = :type AND i.target_id = :id"
            + " RETURNING i.delegation_id, (i.closed_at IS NULL)::int AS waiting) UPDATE"
            + " work_delegation d SET total_count = d.total_count - 1, remaining_count ="
            + " d.remaining_count - gone.waiting, status = CASE WHEN d.remaining_count ="
            + " gone.waiting THEN 'RETURNED' ELSE d.status END, closed_at = CASE WHEN"
            + " d.remaining_count = gone.waiting THEN coalesce(d.closed_at, now()) END FROM gone"
            + " WHERE d.id = gone.delegation_id",
        targetType,
        targetId);
  }

  private static void run(JdbcClient jdbcClient, String sql, String targetType, long targetId) {
    jdbcClient.sql(sql).param("type", targetType).param("id", targetId).update();
  }
}
