package com.sairo.be.global.support;

import org.springframework.jdbc.core.simple.JdbcClient;

public final class RecentRecords {

  private RecentRecords() {}

  public static void forget(JdbcClient jdbcClient, String targetType, long officeId, long id) {
    jdbcClient
        .sql(
            """
            DELETE FROM recent_record r USING office_membership m
            WHERE m.office_id = :office AND r.membership_id = m.id
              AND r.target_type = :type AND r.target_id = :id
            """)
        .param("office", officeId)
        .param("type", targetType)
        .param("id", id)
        .update();
  }
}
