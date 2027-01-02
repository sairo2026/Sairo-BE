package com.sairo.be.support;

import java.util.HashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

public record TableReads(Map<String, Long> scans, Map<String, Long> rows) {

  public static TableReads of(JdbcTemplate jdbc, Runnable work) {
    TableReads before = now(jdbc);
    work.run();
    TableReads after = now(jdbc);
    after.scans().replaceAll((table, count) -> count - before.scans().getOrDefault(table, 0L));
    after.rows().replaceAll((table, count) -> count - before.rows().getOrDefault(table, 0L));
    return after;
  }

  private static TableReads now(JdbcTemplate jdbc) {
    TableReads reads = new TableReads(new HashMap<>(), new HashMap<>());
    jdbc.query(
        "SELECT relname, coalesce(seq_scan, 0) AS scans, coalesce(seq_tup_read, 0)"
            + " + coalesce(idx_tup_fetch, 0) AS tuples FROM pg_stat_xact_user_tables"
            + " WHERE schemaname = 'public'",
        rs -> {
          reads.scans().put(rs.getString("relname"), rs.getLong("scans"));
          reads.rows().put(rs.getString("relname"), rs.getLong("tuples"));
        });
    return reads;
  }
}
