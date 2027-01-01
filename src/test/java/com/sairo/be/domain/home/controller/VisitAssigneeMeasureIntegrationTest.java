package com.sairo.be.domain.home.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.home.repository.CalendarRepository;
import com.sairo.be.domain.home.repository.HomeOverviewRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

@IntegrationTest
class VisitAssigneeMeasureIntegrationTest extends CustomerIntegrationTestBase {

  private static final int COORDINATIONS = 250_000;

  private final LocalDate today = TimeRules.displayDate(Instant.now());
  private final StringBuilder report = new StringBuilder();

  private static final class Recording extends JdbcTemplate {
    private String last;

    Recording(SingleConnectionDataSource source) {
      super(source);
    }

    @Override
    protected void handleWarnings(Statement stmt) throws SQLException {
      if (stmt instanceof PreparedStatement) {
        last =
            stmt.unwrap(PreparedStatement.class).toString().replaceFirst("(?s)^.*? wrapping ", "");
      }
      super.handleWarnings(stmt);
    }
  }

  private void line(String text) {
    report.append(text).append('\n');
  }

  private void run(Connection connection, String sql) throws SQLException {
    long began = System.nanoTime();
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
    line("SEED " + (System.nanoTime() - began) / 1_000_000 + "ms " + sql.split("\\s+")[2]);
  }

  private void seed(
      Connection connection,
      long office,
      long customer,
      long property,
      int count,
      int perDay,
      long[] managers)
      throws SQLException {
    String manager =
        "(ARRAY["
            + String.join(",", Arrays.stream(managers).mapToObj(Long::toString).toList())
            + "]::bigint[])[1 + g % "
            + managers.length
            + "]";
    run(
        connection,
        "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
            + " period_start_date, period_end_date, created_at, updated_at, cancelled_at,"
            + " reschedule_trigger_type, reschedule_raised_at) SELECT "
            + office
            + ", "
            + customer
            + ", "
            + manager
            + ", CASE WHEN g % 100 < 5 THEN 'TIME_COLLECTING' WHEN g % 100 < 10 THEN"
            + " 'COORDINATABLE' WHEN g % 100 < 13 THEN 'FINAL_CONFIRMATION_REQUIRED' WHEN g % 100 <"
            + " 28 THEN 'CONFIRMED' WHEN g % 100 < 30 THEN 'RESCHEDULE_REQUIRED' WHEN g % 100 < 85"
            + " THEN 'VISIT_COMPLETED' WHEN g % 100 < 93 THEN 'VISIT_INCOMPLETE' ELSE 'CANCELLED'"
            + " END, current_date - 8 - ((g * 31) % 700), current_date - 1 - ((g * 31) % 700),"
            + " now() - interval '40 days' - ((g * 31) % 700) * interval '1 day', now() - interval"
            + " '40 days', CASE WHEN g % 100 >= 93 THEN now() - interval '40 days' END, CASE WHEN g"
            + " % 100 BETWEEN 28 AND 29 THEN 'SCHEDULE_CHANGED' END, CASE WHEN g % 100 BETWEEN 28"
            + " AND 29 THEN now() - interval '1 day' END FROM generate_series(1, "
            + count
            + ") g");
    run(
        connection,
        "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id, sort_order,"
            + " property_office_id) SELECT vc.id, vc.office_id, "
            + property
            + " + k, k, vc.office_id FROM visit_coordination vc CROSS JOIN generate_series(0, 1) k"
            + " WHERE vc.office_id = "
            + office);
    String start =
        "CASE WHEN vc.status IN ('CONFIRMED', 'RESCHEDULE_REQUIRED') THEN (date_trunc('day', now()"
            + " AT TIME ZONE 'Asia/Seoul') + (vc.id % "
            + perDay
            + ") * interval '1 day' + (9 + (vc.id % 8)) * interval '1 hour' + cp.sort_order *"
            + " interval '45 minutes') AT TIME ZONE 'Asia/Seoul' ELSE (vc.period_start_date +"
            + " interval '10 hours' + cp.sort_order * interval '45 minutes') AT TIME ZONE"
            + " 'Asia/Seoul' END";
    run(
        connection,
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order, result, actual_visited_at)"
            + " SELECT x.coordination_id, x.office_id, x.candidate, x.start_at, x.start_at +"
            + " interval '30 minutes', x.sort_order, x.result, CASE WHEN x.result = 'COMPLETED'"
            + " THEN x.start_at END FROM (SELECT vc.id AS coordination_id, vc.office_id, cp.id AS"
            + " candidate, cp.sort_order, "
            + start
            + " AS start_at, CASE vc.status WHEN 'VISIT_COMPLETED' THEN 'COMPLETED' WHEN"
            + " 'VISIT_INCOMPLETE' THEN 'NO_SHOW' ELSE 'SCHEDULED' END AS result FROM"
            + " visit_coordination vc JOIN visit_candidate_property cp ON cp.coordination_id ="
            + " vc.id WHERE vc.office_id = "
            + office
            + " AND vc.status IN ('CONFIRMED', 'RESCHEDULE_REQUIRED', 'VISIT_COMPLETED',"
            + " 'VISIT_INCOMPLETE')) x");
  }

  private void own(
      Connection connection, long office, long customer, long property, long member, String start)
      throws SQLException {
    run(
        connection,
        "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
            + " period_start_date, period_end_date) SELECT "
            + office
            + ", "
            + customer
            + ", "
            + member
            + ", 'CONFIRMED', current_date, current_date + 30 FROM generate_series(1, 30)");
    run(
        connection,
        "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id, sort_order,"
            + " property_office_id) SELECT vc.id, vc.office_id, "
            + property
            + ", 0, vc.office_id FROM visit_coordination vc WHERE vc.manager_membership_id = "
            + member
            + " AND NOT EXISTS (SELECT 1 FROM visit_candidate_property p WHERE p.coordination_id ="
            + " vc.id)");
    run(
        connection,
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order) SELECT vc.id, vc.office_id,"
            + " cp.id, "
            + start
            + ", "
            + start
            + " + interval '30 minutes', 0 FROM visit_coordination vc JOIN"
            + " visit_candidate_property cp ON cp.coordination_id = vc.id WHERE"
            + " vc.manager_membership_id = "
            + member
            + " AND NOT EXISTS (SELECT 1 FROM visit_schedule_item s WHERE s.coordination_id ="
            + " vc.id)");
  }

  private void measure(
      Connection connection, Recording jdbc, String name, Supplier<Integer> work, boolean plan)
      throws SQLException {
    List<Double> evicted = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      jdbc.queryForObject(
          "SELECT count(*) FROM pg_buffercache b WHERE b.relfilenode IS NOT NULL AND"
              + " pg_buffercache_evict(b.bufferid)",
          Long.class);
      evicted.add(time(work));
    }
    List<Double> warm = new ArrayList<>();
    int rows = 0;
    for (int i = 0; i < 9; i++) {
      warm.add(time(work));
      rows = work.get();
    }
    warm.sort(null);
    line(
        "MEASURE %s rows=%d evicted=%s warmMedian=%.1f warmMax=%.1f"
            .formatted(name, rows, evicted, warm.get(4), warm.get(8)));
    if (plan) {
      work.get();
      String sql = jdbc.last;
      try (Statement statement = connection.createStatement();
          ResultSet rs = statement.executeQuery("EXPLAIN (ANALYZE, BUFFERS) " + sql)) {
        while (rs.next()) {
          line("    " + rs.getString(1));
        }
      }
    }
  }

  private static double time(Supplier<Integer> work) {
    long began = System.nanoTime();
    work.get();
    return Math.round((System.nanoTime() - began) / 100_000.0) / 10.0;
  }

  private CalendarRepository.Filter filter(long office, Long assignee, boolean includeDone) {
    return new CalendarRepository.Filter(
        office,
        assignee,
        today.minusDays(12),
        today.plusDays(29),
        Set.of(CalendarRepository.Kind.VISIT),
        includeDone,
        today,
        null);
  }

  @Test
  void 한_사무소_한_달_방문에서_담당자별_조회를_잰다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var second = newStaff(OfficeMembershipRole.OWNER);
    long[] crowd = new long[4];
    for (int i = 0; i < 4; i++) {
      crowd[i] = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    }
    long none = staffIn(owner.office(), OfficeMembershipRole.DEPUTY).membership().getId();
    long last = staffIn(owner.office(), OfficeMembershipRole.DEPUTY).membership().getId();
    long office = owner.office().getId();
    long other = second.office().getId();
    long boss = second.membership().getId();
    long customer = insertCustomer(office, owner.membership().getId(), "측정 고객");
    long property = createProperty(cookieOf(owner), "측정 매물", categoryIdOf("APARTMENT"));
    long customer2 = insertCustomer(other, boss, "측정 고객");
    long property2 = createProperty(cookieOf(second), "측정 매물", categoryIdOf("APARTMENT"));
    Path out = Path.of("build/measure.txt");
    try (Connection connection = jdbcTemplate.getDataSource().getConnection()) {
      Consumer<String> sql =
          text -> {
            try (Statement statement = connection.createStatement()) {
              statement.execute(text);
            } catch (SQLException e) {
              throw new IllegalStateException(e);
            }
          };
      connection.setAutoCommit(true);
      sql.accept("SET statement_timeout = 0");
      sql.accept("SET session_replication_role = replica");
      sql.accept("CREATE EXTENSION IF NOT EXISTS pg_buffercache");
      seed(connection, office, customer, property, COORDINATIONS, 30, crowd);
      String tail = "((current_date + 29) + interval '23 hours') AT TIME ZONE 'Asia/Seoul'";
      own(connection, office, customer, property, last, tail);
      own(
          connection,
          office,
          customer,
          property,
          last,
          "((now() AT TIME ZONE 'Asia/Seoul')::date + interval '23 hours') AT TIME ZONE"
              + " 'Asia/Seoul'");
      own(
          connection,
          other,
          customer2,
          property2,
          boss,
          "(current_date + interval '1 day') AT TIME ZONE 'Asia/Seoul'");
      run(
          connection,
          "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
              + " scheduled_start_at, scheduled_end_at, sort_order, result) SELECT"
              + " s.coordination_id, s.office_id, s.candidate_property_id, now() - interval '9"
              + " days' + n * interval '1 second', now() - interval '8 days' + n * interval '1"
              + " second', 1, 'CANCELLED' FROM (SELECT * FROM visit_schedule_item WHERE office_id ="
              + " "
              + other
              + " ORDER BY id LIMIT 1) s, generate_series(1, 20000) n");
      run(
          connection,
          "INSERT INTO visit_request (condition_id, approval_id, property_id, applicant_office_id,"
              + " applicant_membership_id, coordination_id, candidate_property_id,"
              + " requested_start_at, requested_end_at, expected_duration_minutes, submitted_at,"
              + " property_office_id) SELECT 1, 1, 1, vc.office_id, vc.manager_membership_id,"
              + " vc.id, vc.id, now(), now() + interval '30 minutes', 30, now() - vc.id * interval"
              + " '1 second', vc.office_id FROM visit_coordination vc WHERE vc.status ="
              + " 'COORDINATABLE' ORDER BY vc.id LIMIT 6000");
      sql.accept("SET session_replication_role = origin");
      sql.accept(
          "CREATE INDEX IF NOT EXISTS ix_visit_schedule_item_office_start_active ON"
              + " visit_schedule_item (office_id, scheduled_start_at) WHERE result <>"
              + " 'CANCELLED'");
      sql.accept(
          "CREATE INDEX IF NOT EXISTS ix_visit_coordination_visit_cover ON visit_coordination (id)"
              + " INCLUDE (office_id, status, customer_id)");
      for (String table :
          List.of(
              "visit_coordination",
              "visit_candidate_property",
              "visit_schedule_item",
              "visit_request")) {
        sql.accept("VACUUM ANALYZE " + table);
      }
      var source = new SingleConnectionDataSource(connection, true);
      var jdbc = new Recording(source);
      var calendar = new CalendarRepository(JdbcClient.create(jdbc));
      var home = new HomeOverviewRepository(JdbcClient.create(jdbc));
      line(
          "FACT window="
              + jdbc.queryForMap(
                  "SELECT count(*) AS total, count(*) FILTER (WHERE result = 'SCHEDULED') AS"
                      + " scheduled, count(DISTINCT coordination_id) AS coordinations FROM"
                      + " visit_schedule_item WHERE office_id = ? AND scheduled_start_at >="
                      + " current_date - 12 AND scheduled_start_at < current_date + 30",
                  office));
      line(
          "FACT thirtyDaysMax="
              + jdbc.queryForObject(
                  "SELECT max(c) FROM (SELECT sum(count(*)) OVER (ORDER BY scheduled_start_at::date"
                      + " RANGE BETWEEN CURRENT ROW AND interval '30 days' FOLLOWING) AS c FROM"
                      + " visit_schedule_item WHERE office_id = ? GROUP BY scheduled_start_at::date)"
                      + " d",
                  Long.class,
                  office));
      line("FACT version=" + jdbc.queryForObject("SELECT version()", String.class));
      line("FACT sharedBuffers=" + jdbc.queryForObject("SHOW shared_buffers", String.class));
      Map<String, Long> viewers = new LinkedHashMap<>();
      viewers.put("all", null);
      viewers.put("none", none);
      viewers.put("last", last);
      viewers.put("quarter", crowd[0]);
      for (var viewer : viewers.entrySet()) {
        boolean plan = !viewer.getKey().equals("all");
        for (boolean done : List.of(true, false)) {
          var filter = filter(office, viewer.getValue(), done);
          String name = viewer.getKey() + (done ? ".done" : ".open");
          measure(
              connection,
              jdbc,
              "items." + name,
              () -> calendar.items(filter, null, 51).size(),
              plan);
          measure(connection, jdbc, "days." + name, () -> calendar.counts(filter).size(), plan);
        }
        Instant start = TimeRules.startOfDisplayDay(today);
        measure(
            connection,
            jdbc,
            "home." + viewer.getKey(),
            () ->
                home.rows(
                        office,
                        none,
                        viewer.getValue(),
                        true,
                        null,
                        today,
                        start,
                        TimeRules.endOfDisplayDayExclusive(today),
                        start,
                        new HomeOverviewRepository.Limits(21, 11, 11, 11))
                    .size(),
            plan);
      }
      for (String index : List.of("v169", "extra")) {
        if (index.equals("extra")) {
          sql.accept(
              "CREATE INDEX tmp_open ON visit_schedule_item (office_id, scheduled_start_at, id)"
                  + " INCLUDE (coordination_id) WHERE result <> 'CANCELLED'");
          sql.accept("VACUUM ANALYZE visit_schedule_item");
        }
        for (Long viewer : Arrays.asList(null, boss)) {
          var filter = filter(other, viewer, true);
          String name = "cancelled." + index + (viewer == null ? ".all" : ".one");
          measure(
              connection,
              jdbc,
              "items." + name,
              () -> calendar.items(filter, null, 51).size(),
              true);
        }
        var busy = filter(office, none, true);
        measure(
            connection,
            jdbc,
            "items.none." + index,
            () -> calendar.items(busy, null, 51).size(),
            true);
      }
      sql.accept("DROP INDEX tmp_open");
      for (boolean managerIndex : List.of(false, true)) {
        if (managerIndex) {
          sql.accept("CREATE INDEX tmp_manager ON visit_coordination (manager_membership_id, id)");
          sql.accept("VACUUM ANALYZE visit_coordination");
        }
        for (var viewer : viewers.entrySet()) {
          if (viewer.getValue() == null) {
            continue;
          }
          for (boolean done : List.of(true, false)) {
            var filter = filter(office, viewer.getValue(), done);
            String name = "managerIndex=" + managerIndex + "." + viewer.getKey() + "." + done;
            String first =
                "SELECT s.*, p.name FROM (SELECT si.id, si.scheduled_start_at FROM"
                    + " visit_schedule_item si JOIN visit_coordination vc ON vc.id ="
                    + " si.coordination_id AND vc.office_id = si.office_id WHERE si.office_id = "
                    + office
                    + (done ? " AND si.result <> 'CANCELLED'" : " AND si.result = 'SCHEDULED'")
                    + " AND si.scheduled_start_at >= now() - interval '12 days' AND"
                    + " si.scheduled_start_at < now() + interval '30 days' AND"
                    + " vc.manager_membership_id = "
                    + viewer.getValue()
                    + " ORDER BY si.scheduled_start_at, si.id LIMIT 51) k JOIN visit_schedule_item"
                    + " s ON s.id = k.id JOIN visit_candidate_property c ON c.id ="
                    + " s.candidate_property_id LEFT JOIN property p ON p.id = c.property_id ORDER"
                    + " BY k.scheduled_start_at, k.id";
            measure(
                connection,
                jdbc,
                "idsFirst." + name,
                () ->
                    jdbc.query(connection1 -> connection1.prepareStatement(first), (rs, n) -> 1)
                        .size(),
                true);
            if (managerIndex) {
              measure(
                  connection,
                  jdbc,
                  "items." + name,
                  () -> calendar.items(filter, null, 51).size(),
                  true);
              measure(connection, jdbc, "days." + name, () -> calendar.counts(filter).size(), true);
            }
          }
        }
      }
    } finally {
      Files.createDirectories(out.getParent());
      Files.writeString(out, report.toString());
    }
    assertThat(report).isNotEmpty();
  }
}
