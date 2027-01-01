package com.sairo.be.domain.home.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.home.repository.HomeSummaryRepository;
import com.sairo.be.domain.home.repository.HomeSummaryRepository.CalendarVisitRow;
import com.sairo.be.domain.home.repository.HomeSummaryRepository.VisitRow;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@IntegrationTest
class HomeVisitPageIntegrationTest extends VisitOutcomeTestBase {

  private static final int VISITS = 2_000;
  private static final int PAGE = 20;
  private static final int EXCLUDED = 200;

  @Autowired private DataSource dataSource;
  @Autowired private PlatformTransactionManager transactions;
  @Autowired private HomeSummaryRepository repository;
  @Autowired private ObjectMapper objectMapper;

  @Test
  void 고객이_정해지지_않은_방문이_앞에_있어도_홈은_정상_방문으로_자리를_채운다() throws Exception {
    SelectionFixture fixture = confirmed();
    long office = fixture.base().owner().office().getId();
    long known = scheduledItem(fixture.coordinationId());
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET scheduled_start_at = ?, scheduled_end_at = ? WHERE id = ?",
        Timestamp.from(at(today(), "12:00")),
        Timestamp.from(at(today(), "12:30")),
        known);
    long undecided = insertUndecided(fixture, at(today(), "08:00"));
    Instant from = at(today(), "00:00");
    Instant to = at(today().plusDays(1), "00:00");

    assertThat(repository.scheduledVisits(office, null, from, to))
        .extracting(VisitRow::itemId)
        .containsExactly(known);
    assertThat(repository.scheduledVisits(office, null, from, to, 1))
        .extracting(VisitRow::itemId)
        .containsExactly(known);
    assertThat(repository.calendarVisits(office, null, from, to))
        .extracting(CalendarVisitRow::itemId)
        .containsExactly(undecided, known);
    assertThat(repository.calendarVisits(office, null, from, to, 1, 0))
        .extracting(CalendarVisitRow::itemId)
        .containsExactly(undecided);
    assertThat(repository.calendarVisits(office, null, from, to, 1, 1))
        .extracting(CalendarVisitRow::itemId)
        .containsExactly(known);
  }

  @Test
  void 홈과_달력은_방문_한_쪽을_먼저_정한_뒤_그_수만큼만_매물과_고객을_읽는다() throws Exception {
    SelectionFixture fixture = confirmed();
    long office = fixture.base().owner().office().getId();
    Instant from = at(today(), "00:00");
    Instant to = at(today().plusDays(1), "00:00");
    var explaining = new ExplainingJdbcTemplate(dataSource);
    var explained = new HomeSummaryRepository(JdbcClient.create(explaining));

    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              insertVisits(fixture);

              for (String sequential : List.of("on", "off")) {
                jdbcTemplate.execute("SET LOCAL enable_seqscan = " + sequential);
                assertThat(explained.scheduledVisits(office, null, from, to, PAGE)).hasSize(PAGE);
                assertPage(explaining.plan, List.of("property", "customer"));
                assertThat(explained.calendarVisits(office, null, from, to, PAGE, 0)).hasSize(PAGE);
                assertPage(explaining.plan, List.of("property"));
              }
            });
  }

  @Test
  void 홈과_달력에서_빠질_방문이_앞에_있으면_그_방문까지만_더_읽는다() throws Exception {
    SelectionFixture fixture = confirmed();
    long office = fixture.base().owner().office().getId();
    Instant from = at(today(), "00:00");
    Instant to = at(today().plusDays(1), "00:00");
    var explaining = new ExplainingJdbcTemplate(dataSource);
    var explained = new HomeSummaryRepository(JdbcClient.create(explaining));

    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              insertVisits(fixture);
              String leading =
                  " WHERE id IN (SELECT id FROM visit_schedule_item WHERE office_id = ?"
                      + " AND scheduled_start_at >= ? ORDER BY scheduled_start_at, id LIMIT ?)";
              Object[] chosen = {office, Timestamp.from(at(today(), "00:10")), EXCLUDED};

              jdbcTemplate.update(
                  "UPDATE visit_schedule_item SET result = 'NO_SHOW'" + leading, chosen);
              jdbcTemplate.execute("ANALYZE visit_schedule_item");
              assertThat(explained.scheduledVisits(office, null, from, to, PAGE)).hasSize(PAGE);
              assertThat(scannedVisits(explaining.plan))
                  .as(scans(explaining.plan))
                  .isBetween((double) EXCLUDED, (double) EXCLUDED + 2 * PAGE);

              jdbcTemplate.update(
                  "UPDATE visit_schedule_item SET result = 'CANCELLED'" + leading, chosen);
              jdbcTemplate.execute("ANALYZE visit_schedule_item");
              assertThat(explained.calendarVisits(office, null, from, to, PAGE, 0)).hasSize(PAGE);
              assertThat(scannedVisits(explaining.plan))
                  .as(scans(explaining.plan))
                  .isLessThanOrEqualTo(EXCLUDED + 2 * PAGE);
            });
  }

  @Test
  void 실행계획_기록() throws Exception {
    List<String> lines = new ArrayList<>();
    for (boolean one : List.of(true, false)) {
      SelectionFixture fixture = confirmed();
      long office = fixture.base().owner().office().getId();
      Instant from = at(today(), "00:00");
      Instant to = at(today().plusDays(1), "00:00");
      var explaining = new ExplainingJdbcTemplate(dataSource);
      var explained = new HomeSummaryRepository(JdbcClient.create(explaining));
      new TransactionTemplate(transactions)
          .executeWithoutResult(
              status -> {
                status.setRollbackOnly();
                if (one) {
                  insertVisitsOfOneProperty(fixture);
                } else {
                  insertVisits(fixture);
                }
                for (String sequential : List.of("on", "off")) {
                  jdbcTemplate.execute("SET LOCAL enable_seqscan = " + sequential);
                  explained.scheduledVisits(office, null, from, to, PAGE);
                  lines.add(one + " " + sequential + " 홈 " + scans(explaining.plan));
                  explained.calendarVisits(office, null, from, to, PAGE, 0);
                  lines.add(one + " " + sequential + " 달력 " + scans(explaining.plan));
                }
                jdbcTemplate.execute("SET LOCAL enable_seqscan = on");
                for (String result : List.of("NO_SHOW", "CANCELLED")) {
                  jdbcTemplate.update(
                      "UPDATE visit_schedule_item SET result = ? WHERE id IN (SELECT id FROM"
                          + " visit_schedule_item WHERE office_id = ? AND scheduled_start_at >= ?"
                          + " ORDER BY scheduled_start_at, id LIMIT ?)",
                      result,
                      office,
                      Timestamp.from(at(today(), "00:10")),
                      EXCLUDED);
                  jdbcTemplate.execute("ANALYZE visit_schedule_item");
                  explained.scheduledVisits(office, null, from, to, PAGE);
                  lines.add(one + " " + result + " 홈 " + scans(explaining.plan));
                  explained.calendarVisits(office, null, from, to, PAGE, 0);
                  lines.add(one + " " + result + " 달력 " + scans(explaining.plan));
                }
              });
    }
    throw new AssertionError(String.join("\n", lines));
  }

  private void insertVisitsOfOneProperty(SelectionFixture fixture) {
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until) SELECT vc.office_id, '계획 ' || g, vc.manager_membership_id,"
            + " '직접 입력', '상담', now() + interval '1 year' FROM visit_coordination vc"
            + " CROSS JOIN generate_series(1, ?) g WHERE vc.id = ?",
        VISITS,
        fixture.coordinationId());
    jdbcTemplate.update(
        "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
            + " period_start_date, period_end_date) SELECT vc.office_id, c.id,"
            + " vc.manager_membership_id, 'COORDINATABLE', vc.period_start_date, vc.period_end_date"
            + " FROM visit_coordination vc JOIN customer c ON c.office_id = vc.office_id"
            + " AND c.name LIKE '계획 %' WHERE vc.id = ?",
        fixture.coordinationId());
    jdbcTemplate.update(
        "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
            + " property_office_id, sort_order) SELECT vc.id, vc.office_id, first.property_id,"
            + " first.property_office_id, 1 FROM visit_coordination vc JOIN customer c"
            + " ON c.id = vc.customer_id AND c.name LIKE '계획 %' CROSS JOIN (SELECT office_id,"
            + " property_id, property_office_id FROM visit_candidate_property"
            + " WHERE coordination_id = ? LIMIT 1) first WHERE vc.office_id = first.office_id",
        fixture.coordinationId());
    jdbcTemplate.update(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order) SELECT vcp.coordination_id,"
            + " vcp.office_id, vcp.id, ?::timestamptz + (row_number() OVER (ORDER BY vcp.id))"
            + " * interval '30 seconds', ?::timestamptz + (row_number() OVER (ORDER BY vcp.id))"
            + " * interval '30 seconds' + interval '20 minutes', 1"
            + " FROM visit_candidate_property vcp JOIN visit_coordination vc"
            + " ON vc.id = vcp.coordination_id JOIN customer c ON c.id = vc.customer_id"
            + " AND c.name LIKE '계획 %' WHERE vcp.office_id = (SELECT office_id"
            + " FROM visit_coordination WHERE id = ?)",
        Timestamp.from(at(today(), "00:10")),
        Timestamp.from(at(today(), "00:10")),
        fixture.coordinationId());
    jdbcTemplate.execute(
        "ANALYZE customer, property, visit_coordination, visit_candidate_property,"
            + " visit_schedule_item");
  }

  private String scans(String json) {
    return nodes(objectMapper.readTree(json).get(0).get("Plan")).stream()
        .filter(node -> node.has("Relation Name"))
        .map(
            node ->
                "%s %s %s 읽은 행 %.0f, 반환 %.0f, 반복 %s"
                    .formatted(
                        text(node, "Relation Name"),
                        text(node, "Node Type"),
                        text(node, "Index Name"),
                        scanned(node),
                        rows(node),
                        node.get("Actual Loops")))
        .collect(Collectors.joining(" | "));
  }

  private double scannedVisits(String json) {
    return nodes(objectMapper.readTree(json).get(0).get("Plan")).stream()
        .filter(node -> text(node, "Relation Name").equals("visit_schedule_item"))
        .mapToDouble(HomeVisitPageIntegrationTest::scanned)
        .sum();
  }

  private void assertPage(String json, List<String> named) {
    JsonNode root = objectMapper.readTree(json).get(0).get("Plan");
    List<JsonNode> limits =
        nodes(root).stream().filter(node -> text(node, "Node Type").equals("Limit")).toList();
    assertThat(limits).as(scans(json)).hasSize(1);
    JsonNode limit = limits.getFirst();
    assertThat(rows(limit)).isEqualTo(PAGE);
    List<JsonNode> chosen = nodes(limit);
    assertThat(chosen)
        .as(scans(json))
        .noneMatch(node -> named.contains(text(node, "Relation Name")))
        .anyMatch(node -> text(node, "Relation Name").equals("visit_schedule_item"));
    for (String table : named) {
      assertThat(nodes(root))
          .as(scans(json))
          .filteredOn(node -> text(node, "Relation Name").equals(table))
          .isNotEmpty()
          .allSatisfy(node -> assertThat(scanned(node)).isLessThanOrEqualTo(PAGE));
    }
    assertThat(scannedVisits(json)).as(scans(json)).isLessThanOrEqualTo(2 * PAGE);
  }

  private static List<JsonNode> nodes(JsonNode node) {
    List<JsonNode> found = new ArrayList<>(List.of(node));
    if (node.has("Plans")) {
      node.get("Plans").forEach(child -> found.addAll(nodes(child)));
    }
    return found;
  }

  private static String text(JsonNode node, String field) {
    return node.has(field) ? node.get(field).stringValue() : "";
  }

  private static double rows(JsonNode node) {
    return node.get("Actual Rows").doubleValue() * node.get("Actual Loops").doubleValue();
  }

  private static double scanned(JsonNode node) {
    double removed = 0;
    for (String reason : List.of("Rows Removed by Filter", "Rows Removed by Index Recheck")) {
      removed += node.has(reason) ? node.get(reason).doubleValue() : 0;
    }
    return rows(node) + removed * node.get("Actual Loops").doubleValue();
  }

  private long insertUndecided(SelectionFixture fixture, Instant start) {
    long coordination =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
                + " period_start_date, period_end_date) SELECT office_id, NULL,"
                + " manager_membership_id, 'TIME_COLLECTING', period_start_date, period_end_date"
                + " FROM visit_coordination WHERE id = ? RETURNING id",
            Long.class,
            fixture.coordinationId());
    long candidate =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
                + " property_office_id, sort_order) SELECT ?, office_id, property_id,"
                + " property_office_id, 1 FROM visit_candidate_property WHERE coordination_id = ?"
                + " LIMIT 1 RETURNING id",
            Long.class,
            coordination,
            fixture.coordinationId());
    return jdbcTemplate.queryForObject(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order) SELECT coordination_id,"
            + " office_id, id, ?, ?, 1 FROM visit_candidate_property WHERE id = ? RETURNING id",
        Long.class,
        Timestamp.from(start),
        Timestamp.from(start.plusSeconds(1800)),
        candidate);
  }

  private void insertVisits(SelectionFixture fixture) {
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until) SELECT vc.office_id, '계획 ' || g, vc.manager_membership_id,"
            + " '직접 입력', '상담', now() + interval '1 year' FROM visit_coordination vc"
            + " CROSS JOIN generate_series(1, ?) g WHERE vc.id = ?",
        VISITS,
        fixture.coordinationId());
    jdbcTemplate.update(
        "INSERT INTO property (office_id, category_id, name, address, occupancy_status,"
            + " managing_membership_id, registration_stage) SELECT p.office_id, p.category_id,"
            + " '계획 ' || g, '계획로 ' || g, p.occupancy_status, p.managing_membership_id,"
            + " p.registration_stage FROM property p CROSS JOIN generate_series(1, ?) g"
            + " WHERE p.id = (SELECT min(property_id) FROM visit_candidate_property"
            + " WHERE coordination_id = ?)",
        VISITS,
        fixture.coordinationId());
    jdbcTemplate.update(
        "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
            + " period_start_date, period_end_date) SELECT vc.office_id, c.id,"
            + " vc.manager_membership_id, 'COORDINATABLE', vc.period_start_date, vc.period_end_date"
            + " FROM visit_coordination vc JOIN customer c ON c.office_id = vc.office_id"
            + " AND c.name LIKE '계획 %' WHERE vc.id = ?",
        fixture.coordinationId());
    jdbcTemplate.update(
        "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
            + " property_office_id, sort_order) SELECT vc.id, vc.office_id, p.id, p.office_id, 1"
            + " FROM visit_coordination vc JOIN customer c ON c.id = vc.customer_id"
            + " AND c.name LIKE '계획 %' JOIN property p ON p.office_id = vc.office_id"
            + " AND p.name = c.name WHERE vc.office_id = (SELECT office_id"
            + " FROM visit_coordination WHERE id = ?)",
        fixture.coordinationId());
    jdbcTemplate.update(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order) SELECT vcp.coordination_id,"
            + " vcp.office_id, vcp.id, ?::timestamptz + (row_number() OVER (ORDER BY vcp.id))"
            + " * interval '30 seconds', ?::timestamptz + (row_number() OVER (ORDER BY vcp.id))"
            + " * interval '30 seconds' + interval '20 minutes', 1"
            + " FROM visit_candidate_property vcp JOIN visit_coordination vc"
            + " ON vc.id = vcp.coordination_id JOIN customer c ON c.id = vc.customer_id"
            + " AND c.name LIKE '계획 %' WHERE vcp.office_id = (SELECT office_id"
            + " FROM visit_coordination WHERE id = ?)",
        Timestamp.from(at(today(), "00:10")),
        Timestamp.from(at(today(), "00:10")),
        fixture.coordinationId());
    jdbcTemplate.execute(
        "ANALYZE customer, property, visit_coordination, visit_candidate_property,"
            + " visit_schedule_item");
  }

  private static final class ExplainingJdbcTemplate extends JdbcTemplate {

    private String plan;

    private ExplainingJdbcTemplate(DataSource dataSource) {
      super(dataSource);
    }

    @Override
    public <T> T query(
        PreparedStatementCreator creator,
        PreparedStatementSetter setter,
        ResultSetExtractor<T> extractor) {
      plan =
          super.query(
              connection -> creator.createPreparedStatement(explaining(connection)),
              setter,
              rs -> {
                rs.next();
                return rs.getString(1);
              });
      return super.query(creator, setter, extractor);
    }

    private static Connection explaining(Connection connection) {
      return (Connection)
          Proxy.newProxyInstance(
              Connection.class.getClassLoader(),
              new Class<?>[] {Connection.class},
              (proxy, method, arguments) -> {
                if (method.getName().equals("prepareStatement")) {
                  arguments[0] = "EXPLAIN (ANALYZE, FORMAT JSON) " + arguments[0];
                }
                try {
                  return method.invoke(connection, arguments);
                } catch (InvocationTargetException e) {
                  throw e.getCause();
                }
              });
    }
  }
}
