package com.sairo.be.domain.task.repository;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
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
class WorkIndexMeasureTest extends CustomerIntegrationTestBase {

  private static void say(String text) {
    System.out.println("MEASURE " + text);
  }

  private String plan(String sql) {
    String explain = "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql;
    jdbcTemplate.queryForObject(explain, String.class);
    JsonNode root =
        JsonMapper.builder()
            .build()
            .readTree(jdbcTemplate.queryForObject(explain, String.class))
            .get(0);
    JsonNode top = root.get("Plan");
    StringBuilder nodes = new StringBuilder();
    nodes(top, nodes);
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

  private void write(String label, String table, String sql) {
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
      jdbcTemplate.execute("VACUUM " + table);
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

  private void compare(
      String index, String table, Map<String, String> queries, Map<String, String> writes) {
    String definition =
        jdbcTemplate.queryForObject(
            "SELECT pg_get_indexdef(CAST(? AS regclass))", String.class, "public." + index);
    for (boolean present : List.of(true, false)) {
      if (!present) {
        jdbcTemplate.execute("DROP INDEX " + index);
      }
      jdbcTemplate.execute("VACUUM (ANALYZE) " + table);
      String label = index + (present ? " with" : " without") + " | ";
      if (present) {
        say(
            label
                + "size "
                + jdbcTemplate.queryForObject(
                    "SELECT pg_size_pretty(pg_relation_size('" + index + "'))", String.class));
      }
      queries.forEach((name, sql) -> say(label + name + " | " + plan(sql)));
      writes.forEach((name, sql) -> write(label + name, table, sql));
    }
    jdbcTemplate.execute(definition);
  }

  private static String due(long office, String condition, Long assignee, int limit) {
    return "SELECT t.id, t.title, t.due_date, t.due_time FROM task t WHERE t.office_id = "
        + office
        + " AND t.status = 'TODO' AND "
        + condition
        + " AND t.due_date <= current_date"
        + (assignee == null ? "" : " AND t.assignee_membership_id = " + assignee)
        + " ORDER BY t.due_date, t.due_time NULLS FIRST, t.id LIMIT "
        + limit;
  }

  private void tasks(long office, long member, int rows, String importance, String kind) {
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, due_time, status,"
            + " importance, task_kind) SELECT ?, '업무 ' || g, ?, current_date + 30 - g % 400,"
            + " CASE WHEN g % 3 = 0 THEN time '09:00' END, CASE WHEN g % 3 = 1 THEN 'DONE' ELSE"
            + " 'TODO' END, "
            + importance
            + ", "
            + kind
            + " FROM generate_series(1, ?) g",
        office,
        member,
        rows);
  }

  @Test
  void 업무와_매물과_계약의_색인을_있을_때와_없을_때로_잰다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var many = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long other = many.office().getId();
    long busy = owner.membership().getId();
    long few = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    long none = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    for (String table : List.of("task", "property", "contract")) {
      jdbcTemplate.execute("ALTER TABLE " + table + " DISABLE TRIGGER USER");
    }
    String normal =
        jdbcTemplate.queryForObject(
            "SELECT column_default FROM information_schema.columns WHERE table_name = 'task' AND"
                + " column_name = 'importance'",
            String.class);
    tasks(office, busy, 300_000, "CASE WHEN g % 10000 = 0 THEN 1 ELSE " + normal + " END", "NULL");
    tasks(office, few, 60, normal, "'RECONTACT'");
    tasks(
        other,
        many.membership().getId(),
        150_000,
        "CASE WHEN g % 5 = 0 THEN 1 ELSE " + normal + " END",
        "CASE WHEN g % 7 = 0 THEN 'RECONTACT' END");
    long category = categoryIdOf("APARTMENT");
    String properties =
        "INSERT INTO property (office_id, category_id, name, address, occupancy_status,"
            + " managing_membership_id, registration_stage, updated_at) SELECT "
            + office
            + ", "
            + category
            + ", '매물 ' || g, '서울시 ' || g, 'VACANT', %d, 'ACTIVE', now() - random() * 900 *"
            + " interval '1 day' FROM generate_series(1, %d) g";
    jdbcTemplate.update(properties.formatted(busy, 200_000));
    jdbcTemplate.update(properties.formatted(few, 40));
    long property = jdbcTemplate.queryForObject("SELECT min(id) FROM property", Long.class);
    String contracts =
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
            + " contract_status, seller_landlord_name, buyer_tenant_name, signed_date,"
            + " balance_due_date, sale_price) SELECT "
            + office
            + ", "
            + property
            + " + g %% 1000, 'SALE', %d, CASE WHEN g %% 5 = 0 THEN 'SIGNED' ELSE 'ENDED' END, 'a',"
            + " 'b', current_date - 100, current_date - 10, 1 FROM generate_series(1, %d) g";
    jdbcTemplate.update(contracts.formatted(busy, 100_000));
    jdbcTemplate.update(contracts.formatted(few, 40));
    for (String table : List.of("task", "property", "contract")) {
      jdbcTemplate.execute("ALTER TABLE " + table + " ENABLE TRIGGER USER");
    }

    Map<String, String> taskWrites = new LinkedHashMap<>();
    taskWrites.put(
        "update 10000 status",
        "UPDATE task SET status = 'DONE', version = version + 1 WHERE id IN (SELECT id FROM task"
            + " WHERE office_id = "
            + office
            + " AND status = 'TODO' ORDER BY id LIMIT 10000)");
    taskWrites.put(
        "insert 10000",
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date) SELECT "
            + office
            + ", '새 업무 ' || g, "
            + busy
            + ", current_date + g % 60 FROM generate_series(1, 10000) g");
    Map<String, String> high = new LinkedHashMap<>();
    high.put("sparse office", due(office, "t.importance = 1", null, 11));
    high.put("sparse mine", due(office, "t.importance = 1", few, 11));
    high.put("dense office", due(other, "t.importance = 1", null, 11));
    compare("ix_task_office_importance_todo", "task", high, taskWrites);
    Map<String, String> recontact = new LinkedHashMap<>();
    recontact.put("sparse office", due(office, "t.task_kind = 'RECONTACT'", null, 21));
    recontact.put("sparse mine none", due(office, "t.task_kind = 'RECONTACT'", none, 21));
    recontact.put("dense office", due(other, "t.task_kind = 'RECONTACT'", null, 21));
    compare("ix_task_office_recontact_todo", "task", recontact, taskWrites);

    Map<String, String> propertyReads = new LinkedHashMap<>();
    Map<String, String> contractReads = new LinkedHashMap<>();
    for (var member : Map.of("few", few, "many", busy, "none", none).entrySet()) {
      propertyReads.put(
          "items " + member.getKey(),
          "SELECT x.id, x.name, x.version, x.updated_at FROM property x WHERE x.office_id = "
              + office
              + " AND x.managing_membership_id = "
              + member.getValue()
              + " AND x.deleted_at IS NULL ORDER BY x.updated_at DESC, x.id DESC LIMIT 101");
      contractReads.put(
          "items " + member.getKey(),
          "SELECT x.id, (SELECT p.name FROM property p WHERE p.id = x.property_id), x.version FROM"
              + " contract x WHERE x.office_id = "
              + office
              + " AND x.managing_membership_id = "
              + member.getValue()
              + " AND x.contract_status IN ('DRAFT', 'SIGNED') ORDER BY x.id DESC LIMIT 101");
    }
    compare(
        "ix_property_office_manager_updated",
        "property",
        propertyReads,
        Map.of(
            "update 10000 updated_at",
            "UPDATE property SET updated_at = now(), version = version + 1 WHERE id IN (SELECT id"
                + " FROM property ORDER BY id LIMIT 10000)",
            "insert 10000",
            properties.formatted(busy, 10_000)));
    compare(
        "ix_contract_office_manager_open",
        "contract",
        contractReads,
        Map.of(
            "update 10000 memo",
            "UPDATE contract SET memo = '메모', version = version + 1 WHERE id IN (SELECT id FROM"
                + " contract ORDER BY id LIMIT 10000)",
            "insert 10000",
            contracts.formatted(busy, 10_000)));
  }
}
