package com.sairo.be.domain.legal.service;

import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OfficePurgePlanMeasureTest extends VisitOutcomeTestBase {

  private static final List<String> RESULTS = new ArrayList<>();
  private static final Pattern ENTRY =
      Pattern.compile("^\\S+ \\S+ \\S+ \\[(\\d+)] LOG:\\s+duration: ([\\d.]+) ms\\s+plan:.*");
  private static final Pattern NODE =
      Pattern.compile(
          "(Seq Scan on \\w+|Index (?:Only )?Scan(?: Backward)? using \\w+ on \\w+"
              + "|Bitmap Index Scan on \\w+|Function Scan on \\w+)");

  private static final class Total {
    private double millis;
    private long calls;
  }

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private InMemoryObjectStorage storage;

  private SingleConnectionDataSource connection() {
    return new SingleConnectionDataSource(
        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), true);
  }

  private void purge(SingleConnectionDataSource source, long office, String before, String note) {
    var jdbc = new JdbcTemplate(source);
    var client = JdbcClient.create(jdbc);
    var purger = new OfficeDataPurger(client, new DeletionObjectCleanup(client, storage));
    new TransactionTemplate(new DataSourceTransactionManager(source))
        .executeWithoutResult(
            status -> {
              if (!before.isEmpty()) {
                jdbc.execute(before);
              }
              purger.execute(office, Instant.now());
              if (note != null) {
                RESULTS.add(
                    note
                        + " locks "
                        + jdbc.queryForList(
                            "SELECT l.locktype, l.mode, l.relation::regclass::text AS relation,"
                                + " count(*) FROM pg_locks l WHERE l.pid = pg_backend_pid()"
                                + " AND (l.locktype <> 'relation' OR l.mode NOT IN"
                                + " ('AccessShareLock', 'RowShareLock', 'RowExclusiveLock'))"
                                + " GROUP BY 1, 2, 3"));
              }
            });
  }

  private static void seed(
      SingleConnectionDataSource source, SelectionFixture fixture, int customers) {
    var jdbc = new JdbcTemplate(source);
    long office = fixture.base().owner().office().getId();
    jdbc.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until) SELECT ?, '고객 ' || g, ?, 'test', 'test', current_date + 30"
            + " FROM generate_series(1, ?) g",
        office,
        fixture.base().owner().membership().getId(),
        customers);
    jdbc.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type, price_min, price_max)"
            + " SELECT id, 'SALE', 1, 2 FROM customer WHERE office_id = ? AND name LIKE '고객 %'",
        office);
  }

  private static void seedFresh(PostgreSQLContainer container, SelectionFixture f, int customers) {
    var source =
        new SingleConnectionDataSource(
            container.getJdbcUrl(), container.getUsername(), container.getPassword(), true);
    try {
      seed(source, f, customers);
    } finally {
      source.destroy();
    }
  }

  private Map<String, String> scans() {
    jdbcTemplate.queryForList("SELECT pg_stat_force_next_flush()");
    return jdbcTemplate
        .queryForList("SELECT relname, seq_scan, seq_tup_read FROM pg_stat_user_tables")
        .stream()
        .collect(
            Collectors.toMap(
                row -> (String) row.get("relname"),
                row -> row.get("seq_scan") + "/" + row.get("seq_tup_read")));
  }

  private static String grown(Map<String, String> before, Map<String, String> after) {
    return after.entrySet().stream()
        .filter(entry -> !entry.getValue().equals(before.get(entry.getKey())))
        .map(
            entry -> {
              String[] now = entry.getValue().split("/");
              String[] old = before.getOrDefault(entry.getKey(), "0/0").split("/");
              return Map.entry(
                  entry.getKey() + " scans=" + (Long.parseLong(now[0]) - Long.parseLong(old[0])),
                  Long.parseLong(now[1]) - Long.parseLong(old[1]));
            })
        .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
        .limit(6)
        .map(entry -> entry.getKey() + " rows=" + entry.getValue())
        .collect(Collectors.joining("; "));
  }

  @ParameterizedTest
  @Order(1)
  @CsvSource({
    "analyzed,new,'',8000,false",
    "analyzed,warm,'',8000,false",
    "tiny,new,'',8000,false",
    "tiny,warm,'',8000,false",
    "tiny,warm,DISCARD PLANS,8000,false",
    "tiny,warm,SET LOCAL plan_cache_mode = force_custom_plan,8000,false",
    "none,new,'',8000,false",
    "none,warm,'',8000,false",
    "tiny,warm,'',16000,false",
    "tiny,warm,DISCARD PLANS,16000,false",
    "analyzed,new,'',1000,true",
    "tiny,new,'',1000,true",
    "tiny,warm,'',1000,true",
    "tiny,warm,DISCARD PLANS,1000,true"
  })
  void measure(String stats, String session, String before, int customers, boolean explain)
      throws Exception {
    String title =
        "%s stats, %s connection, [%s], %d customers%s"
            .formatted(stats, session, before, customers, explain ? ", explained" : "");
    jdbcTemplate.execute("ALTER SYSTEM SET autovacuum = off");
    jdbcTemplate.queryForList("SELECT pg_reload_conf()");
    var tiny = confirmed();
    var target = confirmed();
    var source = connection();
    try {
      if (!"none".equals(stats)) {
        seedFresh(postgres, tiny, 3);
        jdbcTemplate.execute("ANALYZE");
      }
      if ("warm".equals(session)) {
        for (int i = 0; i < 8; i++) {
          purge(source, tiny.base().owner().office().getId(), "", null);
          seedFresh(postgres, tiny, 3);
        }
      }
      seedFresh(postgres, target, customers);
      if ("analyzed".equals(stats)) {
        jdbcTemplate.execute("ANALYZE");
      }
      RESULTS.add(
          "\n=== "
              + title
              + "\nstatistics "
              + jdbcTemplate.queryForList(
                  "SELECT relname, reltuples, relpages, pg_relation_size(oid) / 8192 AS pages"
                      + " FROM pg_class WHERE oid IN ('customer'::regclass,"
                      + " 'customer_demand_condition'::regclass)"));
      var jdbc = new JdbcTemplate(source);
      Integer pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
      if (explain) {
        jdbc.execute("LOAD 'auto_explain'");
        jdbc.execute("SET auto_explain.log_min_duration = 0");
        jdbc.execute("SET auto_explain.log_analyze = on");
        jdbc.execute("SET auto_explain.log_triggers = on");
        jdbc.execute("SET auto_explain.log_nested_statements = on");
      }
      var scans = scans();
      long start = System.nanoTime();
      purge(source, target.base().owner().office().getId(), before, title);
      long millis = (System.nanoTime() - start) / 1_000_000;
      Thread.sleep(1_500);
      jdbc.queryForList("SELECT pg_stat_force_next_flush()");
      jdbc.execute("SELECT 1");
      RESULTS.add(title + "\ntook " + millis + "ms\nseq " + grown(scans, scans()));
      if (explain) {
        RESULTS.add(plans(String.valueOf(pid)));
      }
    } finally {
      source.destroy();
    }
  }

  private String plans(String pid) {
    Map<String, Total> totals = new TreeMap<>();
    List<String> triggers = new ArrayList<>();
    double millis = 0;
    StringBuilder query = null;
    Set<String> nodes = new LinkedHashSet<>();
    List<String> fired = new ArrayList<>();
    boolean planned = false;
    for (String line : (postgres.getLogs() + "\nend").split("\n")) {
      if (query != null && !line.startsWith("\t")) {
        String text = query.toString().replaceAll("\\s+", " ").strip();
        String key = text.substring(0, Math.min(230, text.length())) + "\n      " + nodes;
        Total total = totals.computeIfAbsent(key, ignored -> new Total());
        total.millis += millis;
        total.calls++;
        if (text.startsWith("DELETE FROM") && millis > 20) {
          triggers.add(
              "%.0fms %s".formatted(millis, text.substring(0, Math.min(70, text.length()))));
          fired.forEach(trigger -> triggers.add("    " + trigger));
        }
        query = null;
      }
      Matcher entry = ENTRY.matcher(line);
      if (entry.matches() && entry.group(1).equals(pid)) {
        millis = Double.parseDouble(entry.group(2));
        query = new StringBuilder();
        nodes = new LinkedHashSet<>();
        fired = new ArrayList<>();
        planned = false;
        continue;
      }
      if (query == null) {
        continue;
      }
      planned |= line.contains("(cost=");
      if (!planned) {
        query.append(line.replace("Query Text:", "")).append(' ');
      } else if (line.contains("Trigger ")) {
        fired.add(line.strip());
      } else {
        Matcher node = NODE.matcher(line);
        while (node.find()) {
          nodes.add(node.group(1));
        }
      }
    }
    return "statements\n"
        + totals.entrySet().stream()
            .sorted((a, b) -> Double.compare(b.getValue().millis, a.getValue().millis))
            .limit(24)
            .map(
                entry ->
                    "  %.0fms calls=%d %s"
                        .formatted(entry.getValue().millis, entry.getValue().calls, entry.getKey()))
            .collect(Collectors.joining("\n"))
        + "\ntriggers\n  "
        + String.join("\n  ", triggers);
  }

  @Test
  @Order(2)
  void unindexedForeignKeys() {
    String steps =
        OfficeDataPurger.STEPS.stream()
            .map(step -> "'" + step.table() + "'")
            .collect(Collectors.joining(","));
    RESULTS.add(
        "\n=== foreign keys into purged tables without a leading index\n"
            + jdbcTemplate
                .queryForList(
                    """
                    SELECT c.conrelid::regclass || ' (' || string_agg(a.attname, ',' ORDER BY k.ord)
                             || ') -> ' || c.confrelid::regclass || ' on delete ' || c.confdeltype
                             || ' purged=' || (c.conrelid::regclass::text IN (%1$s)) AS item
                    FROM pg_constraint c
                    CROSS JOIN LATERAL unnest(c.conkey) WITH ORDINALITY k(attnum, ord)
                    JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum
                    WHERE c.contype = 'f' AND c.confrelid::regclass::text IN (%1$s)
                      AND NOT EXISTS (
                        SELECT FROM pg_index i
                        WHERE i.indrelid = c.conrelid AND i.indisvalid
                          AND (i.indpred IS NULL
                               OR pg_get_expr(i.indpred, i.indrelid) ~ '^\\(\\w+ IS NOT NULL\\)$')
                          AND (i.indkey::int2[])[0:cardinality(c.conkey) - 1] @> c.conkey
                          AND (i.indkey::int2[])[0:cardinality(c.conkey) - 1] <@ c.conkey)
                    GROUP BY c.oid, c.conrelid, c.confrelid, c.confdeltype
                    ORDER BY c.confrelid::regclass::text, 1
                    """
                        .formatted(steps),
                    String.class)
                .stream()
                .collect(Collectors.joining("\n")));
  }

  @Test
  @Order(3)
  void report() {
    throw new AssertionError("\n" + String.join("\n", RESULTS));
  }
}
