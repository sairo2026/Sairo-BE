package com.sairo.be.domain.customer.repository;

import com.sairo.be.domain.customer.repository.CustomerFilterRepository.Filter;
import com.sairo.be.domain.customer.repository.CustomerFilterRepository.Position;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@TestPropertySource(properties = "spring.datasource.hikari.maximum-pool-size=2")
class CustomerFilterIndexMeasureTest extends CustomerIntegrationTestBase {

  private static final int OFFICE_ROWS = 500_000;
  private static final Map<String, String> SORTS =
      Map.of("updatedAt", "c.updated_at", "createdAt", "c.created_at");
  private static final String KEY = " (office_id, managing_membership_id, ";
  private static final Map<String, String> INDEXES = new LinkedHashMap<>();

  static {
    INDEXES.put("active_updated", KEY + "updated_at DESC, id DESC) WHERE deleted_at IS NULL");
    INDEXES.put("archived_updated", KEY + "updated_at DESC, id DESC) WHERE deleted_at IS NOT NULL");
    INDEXES.put("active_created", KEY + "created_at DESC, id DESC) WHERE deleted_at IS NULL");
    INDEXES.put("archived_created", KEY + "created_at DESC, id DESC) WHERE deleted_at IS NOT NULL");
  }

  private static void say(String text) {
    System.out.println("MEASURE " + text);
  }

  private void seed(long office, long membership, int rows, String extra) {
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, phone, managing_membership_id, data_source,"
            + " data_purpose, retention_until, created_at, updated_at, deleted_at)"
            + " SELECT ?, '고객 ' || g, '010-' || lpad((g % 10000)::text, 4, '0') || '-' ||"
            + " lpad((g * 7 % 10000)::text, 4, '0'), ?, 'test', 'test', current_date + 400,"
            + " now() - (random() * 1000 + 30) * interval '1 day',"
            + " now() - random() * 30 * interval '1 day', "
            + extra
            + " FROM generate_series(1, ?) g",
        office,
        membership,
        rows);
  }

  private void indexes(List<String> chosen) {
    jdbcTemplate.execute("DROP INDEX IF EXISTS ix_customer_office_manager_updated");
    for (String name : INDEXES.keySet()) {
      jdbcTemplate.execute("DROP INDEX IF EXISTS measure_" + name);
    }
    for (String name : chosen) {
      jdbcTemplate.execute("CREATE INDEX measure_" + name + " ON customer" + INDEXES.get(name));
    }
    jdbcTemplate.execute("VACUUM (ANALYZE) customer");
  }

  private String plan(Filter filter, ListSort sort, Position after) throws Exception {
    Method scan =
        CustomerFilterRepository.class.getDeclaredMethod(
            "scan", Filter.class, ListSort.class, Position.class);
    scan.setAccessible(true);
    String sql =
        "SELECT c.id, c.name, c.updated_at"
            + scan.invoke(null, filter, sort, after)
            + " LIMIT 20000";
    sql =
        sql.replace(":office", String.valueOf(filter.officeId()))
            .replace(":manager", String.valueOf(filter.managerId()));
    if (after != null) {
      sql =
          sql.replace(":afterAt", "timestamptz '" + after.at() + "'")
              .replace(":afterId", String.valueOf(after.id()));
    }
    String explain = "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql;
    jdbcTemplate.queryForObject(explain, String.class);
    JsonNode root =
        JsonMapper.builder()
            .build()
            .readTree(jdbcTemplate.queryForObject(explain, String.class))
            .get(0);
    StringBuilder nodes = new StringBuilder();
    nodes(root.get("Plan"), nodes);
    JsonNode top = root.get("Plan");
    return "ms="
        + root.get("Execution Time")
        + " rows="
        + top.get("Actual Rows")
        + " buffers="
        + (top.get("Shared Hit Blocks").asLong() + top.get("Shared Read Blocks").asLong())
        + nodes;
  }

  private static void nodes(JsonNode node, StringBuilder text) {
    text.append(" > ").append(node.get("Node Type").asString());
    if (node.has("Index Name")) {
      text.append("(").append(node.get("Index Name").asString()).append(")");
    }
    if (node.has("Rows Removed by Filter")) {
      text.append("[removed ").append(node.get("Rows Removed by Filter")).append("]");
    }
    if (node.has("Plans")) {
      node.get("Plans").forEach(child -> nodes(child, text));
    }
  }

  private void write(String label, String sql) {
    double[] ms = new double[3];
    long[] wal = new long[3];
    for (int i = 0; i < 3; i++) {
      int round = i;
      jdbcTemplate.execute("CHECKPOINT");
      jdbcTemplate.execute(
          (ConnectionCallback<Void>)
              connection -> {
                connection.setAutoCommit(false);
                try (var statement = connection.createStatement()) {
                  statement.execute("SET LOCAL session_replication_role = replica");
                  statement.execute("SELECT setseed(0.4)");
                  String before = lsn(statement);
                  long started = System.nanoTime();
                  statement.executeUpdate(sql);
                  ms[round] = (System.nanoTime() - started) / 1_000_000.0;
                  try (var size =
                      statement.executeQuery(
                          "SELECT pg_wal_lsn_diff(pg_current_wal_insert_lsn(), '"
                              + before
                              + "')::bigint")) {
                    size.next();
                    wal[round] = size.getLong(1);
                  }
                } finally {
                  connection.rollback();
                  connection.setAutoCommit(true);
                }
                return null;
              });
      jdbcTemplate.execute("VACUUM customer");
    }
    say(
        label
            + String.format(
                " ms=%.0f/%.0f/%.0f walKB=%d/%d/%d",
                ms[0], ms[1], ms[2], wal[0] / 1024, wal[1] / 1024, wal[2] / 1024));
  }

  private static String lsn(java.sql.Statement statement) throws java.sql.SQLException {
    try (var result = statement.executeQuery("SELECT pg_current_wal_insert_lsn()::text")) {
      result.next();
      return result.getString(1);
    }
  }

  @Test
  void 담당자_조건의_실행계획과_쓰기_비용을_잰다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long[] staff = new long[12];
    for (int i = 0; i < staff.length; i++) {
      staff[i] = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    }
    jdbcTemplate.execute("ALTER TABLE customer DISABLE TRIGGER USER");
    String mixed = "CASE WHEN g % 33 = 0 THEN now() END";
    for (int i = 3; i < staff.length; i++) {
      seed(office, staff[i], (OFFICE_ROWS - 30_000) / 9, mixed);
    }
    seed(office, staff[0], 50, "CASE WHEN g % 10 = 0 THEN now() END");
    seed(office, staff[1], 3_000, mixed);
    seed(office, staff[2], 27_000, "CASE WHEN g <= 5 THEN now() END");
    for (int i = 0; i < 20; i++) {
      var other = newStaff(OfficeMembershipRole.OWNER);
      seed(other.office().getId(), other.membership().getId(), 10_000, mixed);
    }
    jdbcTemplate.execute("ALTER TABLE customer ENABLE TRIGGER USER");
    say(
        "rows "
            + jdbcTemplate.queryForList(
                "SELECT count(*) AS total, count(*) FILTER (WHERE deleted_at IS NOT NULL) AS"
                    + " archived, count(*) FILTER (WHERE office_id = ?) AS office FROM customer",
                office));
    Map<String, List<String>> sets = new LinkedHashMap<>();
    sets.put("none", List.of());
    sets.put("v143", List.of("active_updated"));
    sets.put("v143+archived", List.of("active_updated", "archived_updated"));
    sets.put("v143+created", List.of("active_updated", "active_created"));
    sets.put("all", List.copyOf(INDEXES.keySet()));
    Map<String, Long> managers = new LinkedHashMap<>();
    managers.put("few(50)", staff[0]);
    managers.put("mid(3000)", staff[1]);
    managers.put("fewArchived(27000/5)", staff[2]);
    managers.put("many(52000)", staff[3]);
    for (var set : sets.entrySet()) {
      indexes(set.getValue());
      for (String name : set.getValue()) {
        say(
            set.getKey()
                + " size "
                + name
                + " "
                + jdbcTemplate.queryForObject(
                    "SELECT pg_size_pretty(pg_relation_size('measure_" + name + "'))",
                    String.class));
      }
      for (var manager : managers.entrySet()) {
        for (boolean archived : List.of(false, true)) {
          for (String order : List.of("updatedAt,desc", "createdAt,desc", "createdAt,asc")) {
            Filter filter =
                new Filter(
                    office, manager.getValue(), null, null, null, null, null, null, null, archived);
            ListSort sort = ListSort.parse(order, SORTS);
            for (boolean deep : List.of(false, true)) {
              if (deep && !order.equals("createdAt,desc")) {
                continue;
              }
              Position after =
                  deep ? new Position(Instant.now().minusSeconds(86_400L * 500), 1) : null;
              say(
                  String.join(
                          " | ",
                          set.getKey(),
                          manager.getKey(),
                          archived ? "archived" : "active",
                          order + (deep ? " deep" : ""))
                      + " | "
                      + plan(filter, sort, after));
            }
          }
        }
      }
      write(
          set.getKey() + " | update 10000 updated_at",
          "UPDATE customer SET updated_at = now(), version = version + 1 WHERE id IN (SELECT id"
              + " FROM customer WHERE office_id = "
              + office
              + " AND id % 50 = 7 LIMIT 10000)");
      write(
          set.getKey() + " | insert 10000",
          "INSERT INTO customer (office_id, name, phone, managing_membership_id, data_source,"
              + " data_purpose, retention_until) SELECT "
              + office
              + ", '새 고객 ' || g, '010-1234-' || lpad((g % 10000)::text, 4, '0'), "
              + staff[4]
              + ", 'test', 'test', current_date + 400 FROM generate_series(1, 10000) g");
    }
  }
}
