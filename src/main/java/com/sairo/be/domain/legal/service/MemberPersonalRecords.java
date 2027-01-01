package com.sairo.be.domain.legal.service;

import java.util.List;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;

final class MemberPersonalRecords {

  private static final List<String> TABLES =
      List.of("recent_record", "view_preference", "office_record_scope_member");

  static final String REMAINING =
      TABLES.stream()
          .map(
              table ->
                  "EXISTS (SELECT 1 FROM office_membership pm JOIN "
                      + table
                      + " pr ON pr.membership_id = pm.id WHERE pm.user_id = u.id)")
          .collect(Collectors.joining(" OR ", "(", ")"));

  private MemberPersonalRecords() {}

  static void delete(JdbcClient jdbcClient, long userId) {
    for (String table : TABLES) {
      jdbcClient
          .sql(
              "DELETE FROM "
                  + table
                  + " WHERE membership_id IN (SELECT id FROM office_membership WHERE user_id ="
                  + " :user)")
          .param("user", userId)
          .update();
    }
  }
}
