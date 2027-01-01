package com.sairo.be.perf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.sairo.be.domain.home.repository.HomeSummaryRepository;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.SessionTestSupport;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.session.SessionRepository;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@PerfTest
@SuppressWarnings({"rawtypes", "unchecked"})
class ColdReadProbeTest {

  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
  private static final List<String> TABLES =
      List.of(
          "contract",
          "visit_schedule_item",
          "property_owner_occupant",
          "property_offer",
          "customer",
          "property",
          "visit_coordination",
          "task");
  private static final Map<String, String> SHIPPED =
      new TreeMap<>(
          Map.of(
              "ix_visit_schedule_item_office_start_active",
              "visit_schedule_item (office_id, scheduled_start_at) WHERE result <> 'CANCELLED'",
              "ix_property_owner_occupant_current_cover",
              "property_owner_occupant (property_id, role, start_date)"
                  + " INCLUDE (id, office_id, customer_id, end_date)",
              "ix_property_offer_active_cover",
              "property_offer (property_id) INCLUDE (id, deal_type, status, sale_price,"
                  + " deposit_amount, monthly_rent_amount, premium_amount)"
                  + " WHERE status IN ('AVAILABLE','NEGOTIATING')",
              "ix_visit_coordination_visit_cover",
              "visit_coordination (id) INCLUDE (office_id, status, customer_id)",
              "ix_task_related_property",
              "task (related_property_id) WHERE related_property_id IS NOT NULL"));
  private static final Map<String, String> EXTRA = Map.of();

  @Autowired MockMvc mockMvc;
  @Autowired JdbcTemplate jdbc;
  @Autowired JdbcClient client;
  @Autowired ApplicationContext context;
  @Autowired SessionRepository sessionRepository;

  private final StringBuilder requests =
      new StringBuilder("target,variant,round,latency_ms,pages_read,read_ms,queries,at\n");
  private final StringBuilder statements =
      new StringBuilder("target,variant,round,total_ms,pages_read,pages_hit,read_ms,calls,query\n");
  private Cookie large;
  private Cookie mid;
  private long office;
  private long firstMember;

  @Test
  void probe() throws Exception {
    Map<String, Object> seed =
        jdbc.queryForMap(
            "SELECT office_id, first_member_id FROM perf_seed_office WHERE kind = 'LARGE'");
    office = ((Number) seed.get("office_id")).longValue();
    firstMember = ((Number) seed.get("first_member_id")).longValue();
    Map<String, Object> other =
        jdbc.queryForMap(
            "SELECT office_id, first_member_id FROM perf_seed_office WHERE kind = 'MID'"
                + " ORDER BY office_id LIMIT 1");
    large = owner(office, firstMember);
    mid =
        owner(
            ((Number) other.get("office_id")).longValue(),
            ((Number) other.get("first_member_id")).longValue());
    jdbc.execute("CREATE EXTENSION IF NOT EXISTS pg_buffercache");

    Thread disks = Thread.ofPlatform().daemon().start(this::watchDisks);
    try {
      try {
        taskViews();
      } finally {
        writeCosts();
      }
    } finally {
      disks.interrupt();
      disks.join();
    }
  }

  private void watchDisks() {
    StringBuilder rows =
        new StringBuilder("at,device,reads,ms_per_read,writes,ms_per_write,steal_ticks\n");
    Map<String, long[]> before = new TreeMap<>();
    long stolen = 0;
    try {
      while (!Thread.currentThread().isInterrupted()) {
        Instant at = Instant.now();
        long steal =
            Long.parseLong(
                java.nio.file.Files.readAllLines(java.nio.file.Path.of("/proc/stat"))
                    .getFirst()
                    .trim()
                    .split("\\s+")[8]);
        for (String line :
            java.nio.file.Files.readAllLines(java.nio.file.Path.of("/proc/diskstats"))) {
          String[] field = line.trim().split("\\s+");
          long[] now = new long[4];
          for (int i = 0; i < 4; i++) {
            now[i] = Long.parseLong(field[List.of(3, 6, 7, 10).get(i)]);
          }
          long[] last = before.put(field[2], now);
          if (last == null || (now[0] == last[0] && now[2] == last[2])) {
            continue;
          }
          long reads = now[0] - last[0];
          long writes = now[2] - last[2];
          rows.append(
              String.format(
                  "%s,%s,%d,%.2f,%d,%.2f,%d%n",
                  at,
                  field[2],
                  reads,
                  reads == 0 ? 0 : (now[1] - last[1]) / (double) reads,
                  writes,
                  writes == 0 ? 0 : (now[3] - last[3]) / (double) writes,
                  steal - stolen));
        }
        stolen = steal;
        Thread.sleep(250);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (java.io.IOException e) {
      rows.append("failed,").append(e.getClass().getSimpleName()).append('\n');
    }
    PerfReport.write("probe-disks.csv", rows.toString());
  }

  private void bundles() throws Exception {
    var home = context.getBean(HomeSummaryRepository.class);
    var properties =
        context.getBean(com.sairo.be.domain.property.repository.PropertyReadRepository.class);
    LocalDate today = LocalDate.now(SEOUL);
    Instant from = today.atStartOfDay(SEOUL).toInstant();
    Instant to = today.plusDays(1).atStartOfDay(SEOUL).toInstant();
    LocalDate first = YearMonth.from(today).atDay(1);
    LocalDate last = YearMonth.from(today).atEndOfMonth();
    List<Long> ids =
        jdbc.queryForList(
            "SELECT id FROM property WHERE office_id = ? AND deleted_at IS NULL"
                + " ORDER BY updated_at, id LIMIT 25",
            Long.class,
            office);
    Map<String, Reading> bundles = new TreeMap<>();
    bundles.put("names", () -> properties.findCurrentPartyNames(office, ids, today).size());
    bundles.put("offers", () -> properties.findActiveOffers(ids).size());
    bundles.put("lease-ends", () -> properties.findContractLeaseEnds(ids).size());
    bundles.put("home-visits", () -> home.scheduledVisits(office, null, from, to, 20).size());
    bundles.put("day-visits", () -> home.calendarVisits(office, null, from, to, 20, 0).size());
    bundles.put("day-tasks", () -> home.calendarTasks(office, null, today, false, null).size());
    bundles.put(
        "month-days",
        () ->
            home.calendarDays(
                    office,
                    null,
                    first.atStartOfDay(SEOUL).toInstant(),
                    last.plusDays(1).atStartOfDay(SEOUL).toInstant(),
                    first,
                    last,
                    false,
                    null)
                .size());
    for (var bundle : bundles.entrySet()) {
      Map<String, Reading> forms = new TreeMap<>();
      forms.put("now", setting(bundle.getValue(), 1, false, false));
      forms.put("ahead", setting(bundle.getValue(), 32, false, false));
      forms.put("ahead-bitmap", setting(bundle.getValue(), 32, true, false));
      compare("probe-bundle-" + bundle.getKey() + ".csv", forms);
      for (boolean bitmap : List.of(false, true)) {
        cold();
        setting(bundle.getValue(), 32, bitmap, true).read();
      }
    }
  }

  private Reading setting(Reading reading, int ahead, boolean bitmap, boolean explained) {
    var transaction =
        new org.springframework.transaction.support.TransactionTemplate(
            context.getBean(org.springframework.transaction.PlatformTransactionManager.class));
    transaction.setReadOnly(true);
    String scan = bitmap ? "off" : "on";
    return () ->
        transaction.execute(
            status -> {
              jdbc.queryForList(
                  "SELECT set_config('plan_cache_mode', 'force_custom_plan', true),"
                      + " set_config('effective_io_concurrency', ?, true),"
                      + " set_config('enable_indexscan', ?, true),"
                      + " set_config('enable_indexonlyscan', ?, true)",
                  String.valueOf(ahead),
                  scan,
                  scan);
              if (explained) {
                jdbc.execute("SET LOCAL auto_explain.log_min_duration = 0");
              }
              try {
                return reading.read();
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
  }

  private void ahead(int pages) throws InterruptedException {
    unlimited("ALTER DATABASE sairo_trial_1 SET effective_io_concurrency = " + pages);
    try {
      jdbc.getDataSource()
          .unwrap(com.zaxxer.hikari.HikariDataSource.class)
          .getHikariPoolMXBean()
          .softEvictConnections();
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
    Thread.sleep(1_000);
    assertThat(jdbc.queryForObject("SHOW effective_io_concurrency", String.class))
        .isEqualTo(String.valueOf(pages));
  }

  private interface Reading {
    int read() throws Exception;
  }

  private void compare(String file, Map<String, Reading> forms) throws Exception {
    StringBuilder rows = new StringBuilder("form,round,ms,pages_read,rows,at\n");
    List<String> order = new ArrayList<>(forms.keySet());
    for (Reading form : forms.values()) {
      for (int i = 0; i < 50; i++) {
        form.read();
      }
    }
    for (int round = 1; round <= 7; round++) {
      Collections.rotate(order, 1);
      for (String form : order) {
        cold();
        jdbc.queryForObject("SELECT count(*) FROM office WHERE id = ?", Long.class, office);
        jdbc.execute("SELECT pg_stat_statements_reset()");
        Instant at = Instant.now();
        long start = System.nanoTime();
        int found = forms.get(form).read();
        double elapsed = (System.nanoTime() - start) / 1e6;
        long pages =
            jdbc.queryForObject(
                "SELECT coalesce(sum(shared_blks_read), 0)::bigint FROM pg_stat_statements"
                    + " WHERE dbid = (SELECT oid FROM pg_database"
                    + " WHERE datname = current_database())"
                    + " AND query NOT LIKE '%pg_stat_statements%'",
                Long.class);
        rows.append(String.format("%s,%d,%.1f,%d,%d,%s%n", form, round, elapsed, pages, found, at));
      }
    }
    PerfReport.write(file, rows.toString());
  }

  private void visits() throws Exception {
    var repository = context.getBean(HomeSummaryRepository.class);
    LocalDate today = LocalDate.now(SEOUL);
    Instant from = today.atStartOfDay(SEOUL).toInstant();
    Instant to = today.plusDays(1).atStartOfDay(SEOUL).toInstant();
    String keys =
        "SELECT si.id, vcp.property_id, vc.customer_id FROM visit_schedule_item si"
            + " JOIN visit_coordination vc ON vc.id = si.coordination_id"
            + " AND vc.office_id = si.office_id JOIN visit_candidate_property vcp"
            + " ON vcp.id = si.candidate_property_id AND vcp.coordination_id = vc.id"
            + " WHERE si.office_id = ? AND si.result = 'SCHEDULED' AND vc.status <> 'CANCELLED'"
            + " AND si.scheduled_start_at >= ? AND si.scheduled_start_at < ?"
            + " ORDER BY si.scheduled_start_at, si.id LIMIT 20";
    Reading joined = () -> repository.scheduledVisits(office, null, from, to, 20).size();
    Reading split =
        () -> {
          var found =
              jdbc.queryForList(
                  keys, office, java.sql.Timestamp.from(from), java.sql.Timestamp.from(to));
          try (var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var names =
                List.of(
                    threads.submit(() -> names("property", found, "property_id")),
                    threads.submit(() -> names("customer", found, "customer_id")));
            for (var name : names) {
              name.get();
            }
          }
          return found.size();
        };
    compare("probe-visits.csv", Map.of("joined", joined, "split", split));
  }

  private int names(String table, List<Map<String, Object>> found, String column) {
    return client
        .sql("SELECT id, name FROM " + table + " WHERE id IN (:ids) AND office_id = :office")
        .param("ids", found.stream().map(row -> row.get(column)).distinct().toList())
        .param("office", office)
        .query()
        .listOfRows()
        .size();
  }

  private void roles() throws Exception {
    var repository =
        context.getBean(com.sairo.be.domain.customer.repository.CustomerReadRepository.class);
    List<Long> ids =
        jdbc.queryForList(
            "SELECT c.id FROM customer c WHERE c.office_id = ? AND c.deleted_at IS NULL"
                + " AND NOT EXISTS (SELECT 1 FROM customer_merge_log l"
                + " WHERE l.merged_customer_id = c.id) ORDER BY c.updated_at, c.id LIMIT 25",
            Long.class,
            office);
    Reading single = () -> repository.findRoles(office, ids).size();
    Reading halves =
        () -> {
          try (var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> repository.findRoles(office, ids.subList(0, 12)));
            int rest = repository.findRoles(office, ids.subList(12, 25)).size();
            return rest + first.get().size();
          }
        };
    String flags =
        " SELECT root.id, EXISTS (SELECT 1 FROM closure cl JOIN customer_demand_condition d"
            + " ON d.customer_id = cl.member_id AND d.deleted_at IS NULL"
            + " WHERE cl.root_id = root.id), EXISTS (SELECT 1 FROM closure cl"
            + " JOIN property_owner_occupant oo ON oo.customer_id = cl.member_id"
            + " WHERE cl.root_id = root.id AND oo.role = 'OWNER'), EXISTS (SELECT 1"
            + " FROM closure cl JOIN property_owner_occupant oo ON oo.customer_id = cl.member_id"
            + " WHERE cl.root_id = root.id AND oo.role = 'OCCUPANT')";
    String merged =
        " UNION ALL SELECT cl.root_id, l.merged_customer_id FROM closure cl"
            + " JOIN customer_merge_log l ON l.primary_customer_id = cl.member_id"
            + " JOIN customer member ON member.id = l.merged_customer_id"
            + " AND member.office_id = :office)";
    String roots =
        "WITH RECURSIVE closure(root_id, member_id) AS (SELECT c.id, c.id FROM customer c"
            + " WHERE c.id IN (:ids) AND c.office_id = :office AND NOT EXISTS (SELECT 1"
            + " FROM customer_merge_log l WHERE l.merged_customer_id = c.id)";
    String given =
        "WITH RECURSIVE closure(root_id, member_id) AS (SELECT r.id, r.id"
            + " FROM unnest(ARRAY[:ids]::bigint[]) r(id) WHERE NOT EXISTS (SELECT 1"
            + " FROM customer_merge_log l WHERE l.merged_customer_id = r.id)";
    String shipped = roots + merged + flags + " FROM customer root WHERE root.id IN (:ids)";
    String lean = given + merged + flags + " FROM unnest(ARRAY[:ids]::bigint[]) root(id)";
    String checked = roots + merged + flags + " FROM unnest(ARRAY[:ids]::bigint[]) root(id)";
    Map<String, Reading> forms = new TreeMap<>();
    forms.put("single", single);
    forms.put("halves", halves);
    forms.put("lean", () -> roleRows(lean, ids).size());
    forms.put("checked", () -> roleRows(checked, ids).size());
    assertThat(roleRows(lean, ids)).containsExactlyInAnyOrderElementsOf(roleRows(shipped, ids));
    compare("probe-roles.csv", forms);
    for (var form : Map.of("single", shipped, "lean", lean, "checked", checked).entrySet()) {
      cold();
      PerfReport.write(
          "plans/roles-" + form.getKey() + ".txt",
          String.join("\n", roleRows("EXPLAIN (ANALYZE, BUFFERS) " + form.getValue(), ids)));
    }
    unlimited(
        "CREATE INDEX CONCURRENTLY probe_demand_active ON customer_demand_condition (customer_id)"
            + " WHERE deleted_at IS NULL");
    unlimited("VACUUM (ANALYZE) customer_demand_condition");
    compare("probe-roles-demand-index.csv", forms);
    for (var form : Map.of("single", shipped, "lean", lean).entrySet()) {
      cold();
      PerfReport.write(
          "plans/roles-demand-index-" + form.getKey() + ".txt",
          String.join("\n", roleRows("EXPLAIN (ANALYZE, BUFFERS) " + form.getValue(), ids)));
    }
    unlimited("DROP INDEX CONCURRENTLY probe_demand_active");
  }

  private List<String> roleRows(String sql, List<Long> ids) {
    return client
        .sql(sql)
        .param("ids", ids)
        .param("office", office)
        .query((rs, row) -> rs.getString(1) + tail(rs))
        .list();
  }

  private static String tail(java.sql.ResultSet rs) throws java.sql.SQLException {
    StringBuilder rest = new StringBuilder();
    for (int i = 2; i <= rs.getMetaData().getColumnCount(); i++) {
      rest.append(',').append(rs.getString(i));
    }
    return rest.toString();
  }

  private void contractSlices() throws Exception {
    if (sendContracts("{\"criteria\":{}}", large) != 200) {
      return;
    }
    Long total =
        jdbc.queryForObject(
            "SELECT count(*) FROM contract WHERE office_id = ? AND duplicate_excluded_at IS NULL",
            Long.class,
            office);
    StringBuilder rows = new StringBuilder("sort,manager,position,cache,round,ms,pages_read\n");
    for (int i = 0; i < 200; i++) {
      String sort = i % 2 == 0 ? "signedDate,desc" : "balanceDueDate,desc";
      sendContracts(contracts(sort, null, null), i % 4 < 2 ? large : mid);
    }
    for (String sort :
        List.of(
            "createdAt,desc",
            "signedDate,desc",
            "signedDate,asc",
            "balanceDueDate,desc",
            "balanceDueDate,asc")) {
      for (Long manager : java.util.Arrays.asList(null, firstMember)) {
        for (String position : List.of("first", "second", "middle", "end")) {
          String cursor = contractCursor(sort, manager, position);
          for (int round = 1; round <= 5; round++) {
            cold();
            sendContracts(contracts("createdAt,desc", null, null), mid);
            for (String cache : List.of("cold", "warm")) {
              jdbc.execute("SELECT pg_stat_statements_reset()");
              long start = System.nanoTime();
              assertThat(sendContracts(contracts(sort, manager, cursor), large)).isEqualTo(200);
              double elapsed = (System.nanoTime() - start) / 1e6;
              long pages =
                  jdbc.queryForObject(
                      "SELECT coalesce(sum(shared_blks_read), 0)::bigint FROM pg_stat_statements",
                      Long.class);
              rows.append(
                  String.format(
                      "\"%s\",%s,%s,%s,%d,%.1f,%d%n",
                      sort,
                      manager == null ? "all" : "one",
                      position,
                      cache,
                      round,
                      elapsed,
                      pages));
              if (round == 1) {
                record("contracts " + sort.replace(',', ' ') + " " + position, cache, 1, elapsed);
              }
            }
          }
        }
        PerfReport.write("probe-contract-slices.csv", "contracts," + total + "\n" + rows);
      }
    }
  }

  private String contractCursor(String sort, Long manager, String position) {
    if (position.equals("first")) {
      return null;
    }
    String column =
        sort.startsWith("created")
            ? "created_at"
            : sort.startsWith("signed") ? "signed_date" : "balance_due_date";
    boolean descending = sort.endsWith("desc");
    String where =
        " FROM contract WHERE office_id = "
            + office
            + " AND duplicate_excluded_at IS NULL AND "
            + column
            + " IS NOT NULL"
            + (manager == null ? "" : " AND managing_membership_id = " + manager);
    long count = jdbc.queryForObject("SELECT count(*)" + where, Long.class);
    long offset =
        switch (position) {
          case "second" -> 24;
          case "middle" -> count / 2;
          default -> count - 10;
        };
    Map<String, Object> row =
        jdbc.queryForMap(
            "SELECT id, "
                + (column.equals("created_at") ? column : column + "::timestamp AT TIME ZONE 'UTC'")
                + " AS value"
                + where
                + " ORDER BY "
                + column
                + (descending ? " DESC" : " ASC")
                + ", id DESC OFFSET "
                + offset
                + " LIMIT 1");
    return com.sairo.be.global.support.SliceCursor.encode(
        false,
        new com.sairo.be.global.support.ListSort("c." + column, descending),
        ((java.sql.Timestamp) row.get("value")).toInstant(),
        ((Number) row.get("id")).longValue());
  }

  private static String contracts(String sort, Long manager, String cursor) {
    return "{\"criteria\":{\"sort\":\""
        + sort
        + "\""
        + (manager == null ? "" : ",\"managingMembershipId\":" + manager)
        + "},\"size\":25"
        + (cursor == null ? "" : ",\"cursor\":\"" + cursor + "\"")
        + "}";
  }

  private int sendContracts(String body, Cookie cookie) throws Exception {
    return mockMvc
        .perform(
            post("/api/contracts/slice")
                .cookie(cookie, new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  private Cookie owner(long officeId, long member) {
    long user =
        jdbc.queryForObject(
            "SELECT user_id FROM office_membership WHERE id = ?", Long.class, member);
    var sessions = new SessionTestSupport(sessionRepository);
    var principal = new StaffPrincipal(user, member, officeId, "시험회원", StaffRole.OWNER);
    return sessions.cookie(sessions.createMemberSession(principal, Instant.now(), Instant.now()));
  }

  private void buildIndexes() {
    StringBuilder rows = new StringBuilder("index,build_ms,fresh_bytes,existing_bytes\n");
    var all = new TreeMap<>(SHIPPED);
    all.putAll(EXTRA);
    for (var entry : all.entrySet()) {
      boolean shipped = SHIPPED.containsKey(entry.getKey());
      String name = shipped ? "build_" + entry.getKey() : entry.getKey();
      cold();
      long start = System.nanoTime();
      unlimited(
          "CREATE INDEX CONCURRENTLY "
              + name.substring(0, Math.min(63, name.length()))
              + " ON "
              + entry.getValue());
      double elapsed = (System.nanoTime() - start) / 1e6;
      rows.append(entry.getKey())
          .append(String.format(",%.0f,%d,", elapsed, size(name)))
          .append(shipped ? size(entry.getKey()) : 0)
          .append('\n');
      if (shipped) {
        unlimited("DROP INDEX CONCURRENTLY " + name);
      }
    }
    PerfReport.write("probe-builds.csv", rows.toString());
    unlimited("VACUUM (ANALYZE) " + String.join(", ", TABLES));
  }

  private void unlimited(String sql) {
    jdbc.execute(
        (java.sql.Connection connection) -> {
          try (var statement = connection.createStatement()) {
            statement.execute("SET statement_timeout = 0");
            try {
              statement.execute(sql);
            } finally {
              statement.execute("RESET statement_timeout");
            }
          }
          return null;
        });
  }

  private long size(String index) {
    return jdbc.queryForObject(
        "SELECT pg_relation_size(to_regclass('public.' || ?))", Long.class, index);
  }

  private void requests() throws Exception {
    List<String> variants = new ArrayList<>(List.of("now", "ahead"));
    List<String> targets = List.of("home", "calendar", "property-last");
    String today = LocalDate.now(SEOUL).toString();
    for (String target : targets) {
      for (int i = 0; i < 300; i++) {
        send(target, today, i % 2 == 0 ? large : mid);
      }
    }
    enable(SHIPPED.keySet(), true);
    for (int round = 1; round <= 7; round++) {
      Collections.rotate(variants, 1);
      for (String variant : variants) {
        ahead(variant.equals("ahead") ? 32 : 1);
        for (String target : targets) {
          cold();
          send(target, today, mid);
          jdbc.execute("SELECT pg_stat_statements_reset()");
          Instant at = Instant.now();
          long start = System.nanoTime();
          send(target, today, large);
          record(target, variant, round, (System.nanoTime() - start) / 1e6, at);
        }
      }
    }
    ahead(1);
  }

  private void send(String target, String today, Cookie cookie) throws Exception {
    MockHttpServletRequestBuilder request =
        switch (target) {
          case "home" -> get("/api/home?todayVisitLimit=20").cookie(cookie);
          case "calendar" ->
              get("/api/home/calendar?date=" + today + "&visitLimit=20").cookie(cookie);
          default ->
              post(target.startsWith("customer") ? "/api/customers/slice" : "/api/properties/slice")
                  .cookie(cookie, new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                  .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"criteria\":{},\"edge\":\"LAST\",\"size\":25}");
        };
    assertThat(mockMvc.perform(request).andReturn().getResponse().getStatus()).isEqualTo(200);
  }

  private void taskViews() throws Exception {
    long emptyOffice =
        jdbc.queryForObject(
            "SELECT max(office_id) FROM perf_seed_office WHERE kind = 'MID'", Long.class);
    long emptyFirst =
        jdbc.queryForObject(
            "SELECT first_member_id FROM perf_seed_office WHERE office_id = ?",
            Long.class,
            emptyOffice);
    Map<String, Cookie> viewers = new java.util.LinkedHashMap<>();
    viewers.put("large-owner", large);
    viewers.put("large-agent", member(office, firstMember + 1, StaffRole.AGENT));
    viewers.put("mid-owner", mid);
    viewers.put("mid-owner-none", owner(emptyOffice, emptyFirst));
    viewPages("empty", Map.of("large-owner", large));

    unlimited(
        "INSERT INTO work_assignment_event (office_id, target_type, target_id, action,"
            + " from_membership_id, to_membership_id, actor_membership_id, created_at)"
            + " SELECT t.office_id, 'TASK', t.id, 'CLAIM', NULL, t.assignee_membership_id,"
            + " t.assignee_membership_id, t.created_at FROM task t"
            + " WHERE t.office_id <> "
            + emptyOffice
            + " AND t.id % 10 IN (0, 1, 5) ORDER BY t.id");
    unlimited(
        "INSERT INTO work_assignment_event (office_id, target_type, target_id, action,"
            + " from_membership_id, to_membership_id, actor_membership_id, created_at)"
            + " SELECT t.office_id, 'TASK', t.id, 'ASSIGN', NULL, t.assignee_membership_id,"
            + " CASE WHEN t.assignee_membership_id = s.first_member_id THEN s.first_member_id + 1"
            + " ELSE s.first_member_id END, t.created_at FROM task t"
            + " JOIN perf_seed_office s ON s.office_id = t.office_id WHERE t.office_id <> "
            + emptyOffice
            + " AND t.id % 10 IN (0, 1, 2) ORDER BY t.id");
    unlimited(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) SELECT t.office_id, 'TASK', t.id,"
            + " s.first_member_id + (t.assignee_membership_id - s.first_member_id + k) % 6,"
            + " t.assignee_membership_id, t.created_at FROM task t"
            + " JOIN perf_seed_office s ON s.office_id = t.office_id"
            + " CROSS JOIN generate_series(1, 2) k WHERE t.office_id <> "
            + emptyOffice
            + " AND t.id % 10 IN (3, 4) ORDER BY t.id, k");
    unlimited(
        "INSERT INTO work_assignment_event (office_id, target_type, target_id, action,"
            + " to_membership_id, actor_membership_id, created_at) SELECT w.office_id, 'TASK',"
            + " w.target_id, 'SHARE', w.membership_id, w.shared_by_membership_id, w.created_at"
            + " FROM work_share w WHERE w.target_type = 'TASK' ORDER BY w.target_id");
    unlimited("VACUUM (ANALYZE) task, work_share, work_assignment_event");
    StringBuilder seeded = new StringBuilder("table,action,large_rows,all_rows\n");
    for (String table : List.of("task", "work_share", "work_assignment_event")) {
      String kind =
          switch (table) {
            case "task" -> "status";
            case "work_share" -> "target_type";
            default -> "action";
          };
      for (var row :
          jdbc.queryForList(
              "SELECT "
                  + kind
                  + " AS kind, count(*) FILTER (WHERE office_id = ?) AS mine, count(*) AS n FROM "
                  + table
                  + " GROUP BY 1 ORDER BY 1",
              office)) {
        seeded.append(
            String.format("%s,%s,%s,%s%n", table, row.get("kind"), row.get("mine"), row.get("n")));
      }
    }
    PerfReport.write("probe-task-view-seed.csv", seeded.toString());

    viewPages("filled", viewers);
    viewCounts("now", false);
    unlimited(
        "CREATE INDEX probe_assignment_office ON work_assignment_event"
            + " (office_id, target_type, target_id, id DESC)"
            + " INCLUDE (action, to_membership_id, actor_membership_id)");
    unlimited("VACUUM (ANALYZE) work_share, work_assignment_event");
    viewCounts("index", false);
    unlimited("ALTER TABLE task ADD COLUMN probe_view varchar(10)");
    unlimited(
        "UPDATE task t SET probe_view = CASE WHEN "
            + TASK_SHARED
            + " THEN 'SHARED' WHEN "
            + TASK_ASSIGNED
            + " THEN 'ASSIGNED' ELSE 'PERSONAL' END");
    unlimited(
        "CREATE INDEX probe_task_view ON task"
            + " (office_id, probe_view, status, due_date, due_time, id)");
    unlimited("VACUUM (ANALYZE) task");
    viewCounts("column", true);
    unlimited("DROP INDEX probe_task_view, probe_assignment_office");
    unlimited("ALTER TABLE task DROP COLUMN probe_view");
  }

  private static final String TASK_SHARED =
      "EXISTS (SELECT 1 FROM work_share s WHERE s.office_id = t.office_id"
          + " AND s.target_type = 'TASK' AND s.target_id = t.id)";
  private static final String TASK_ASSIGNED =
      "(SELECT (x.to_membership_id = t.assignee_membership_id AND x.actor_membership_id <>"
          + " t.assignee_membership_id) FROM work_assignment_event x WHERE x.office_id ="
          + " t.office_id AND x.target_type = 'TASK' AND x.target_id = t.id AND x.action IN"
          + " ('ASSIGN','HANDOVER','RECALL','CLAIM') ORDER BY x.id DESC LIMIT 1) IS TRUE";

  private Cookie member(long officeId, long member, StaffRole role) {
    long user =
        jdbc.queryForObject(
            "SELECT user_id FROM office_membership WHERE id = ? AND role = ?",
            Long.class,
            member,
            role.name());
    var sessions = new SessionTestSupport(sessionRepository);
    var principal = new StaffPrincipal(user, member, officeId, "시험회원", role);
    return sessions.cookie(sessions.createMemberSession(principal, Instant.now(), Instant.now()));
  }

  private void viewPages(String data, Map<String, Cookie> viewers) throws Exception {
    List<String[]> calls = new ArrayList<>();
    for (String path : List.of("list", "slice")) {
      for (String view : List.of("ASSIGNED", "PERSONAL", "SHARED", "")) {
        for (String status : List.of("TODO", "")) {
          calls.add(new String[] {path, view, status});
        }
      }
    }
    try (var http = java.net.http.HttpClient.newHttpClient()) {
      for (int i = 0; i < 30; i++) {
        for (String[] call : calls) {
          viewPage(http, call, mid);
        }
      }
      for (var viewer : viewers.entrySet()) {
        for (String[] call : calls) {
          List<Double> first = new ArrayList<>();
          for (int round = 0; round < 5; round++) {
            cold();
            open(http, viewer.getValue());
            first.add(viewPage(http, call, viewer.getValue()));
          }
          List<Double> warm = new ArrayList<>();
          for (int i = 0; i < 25; i++) {
            double elapsed = viewPage(http, call, viewer.getValue());
            if (i >= 5) {
              warm.add(elapsed);
            }
          }
          Collections.sort(warm);
          viewRows.append(
              String.format(
                  "%s,%s,%s,%s,%s,%s,%.1f,%.1f,%.1f%n",
                  data,
                  viewer.getKey(),
                  call[0],
                  call[1].isEmpty() ? "NONE" : call[1],
                  call[2].isEmpty() ? "ALL" : call[2],
                  first.stream()
                      .map(v -> String.format("%.1f", v))
                      .collect(Collectors.joining("/")),
                  warm.get(10),
                  warm.get(18),
                  warm.getLast()));
          PerfReport.write("probe-task-view-http.csv", viewRows.toString());
        }
      }
    }
  }

  private final StringBuilder viewRows =
      new StringBuilder("data,viewer,path,view,status,first_ms,p50_ms,p95_ms,max_ms\n");

  private void open(java.net.http.HttpClient http, Cookie cookie) throws Exception {
    var request =
        java.net.http.HttpRequest.newBuilder(
                java.net.URI.create(
                    "http://127.0.0.1:"
                        + context.getEnvironment().getProperty("local.server.port")
                        + "/api/property-categories"))
            .timeout(java.time.Duration.ofSeconds(60))
            .header("Cookie", cookie.getName() + "=" + cookie.getValue())
            .build();
    assertThat(
            http.send(request, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode())
        .isEqualTo(200);
  }

  private double viewPage(java.net.http.HttpClient http, String[] call, Cookie cookie)
      throws Exception {
    int size = 25;
    String base =
        "http://127.0.0.1:"
            + context.getEnvironment().getProperty("local.server.port")
            + "/api/tasks";
    var request =
        call[0].equals("list")
            ? java.net.http.HttpRequest.newBuilder(
                java.net.URI.create(
                    base
                        + "?size="
                        + size
                        + (call[1].isEmpty() ? "" : "&view=" + call[1])
                        + (call[2].isEmpty() ? "" : "&status=" + call[2])))
            : java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/slice"))
                .header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
                .POST(
                    java.net.http.HttpRequest.BodyPublishers.ofString(
                        "{\"criteria\":{"
                            + java.util.stream.Stream.of(
                                    call[1].isEmpty() ? "" : "\"view\":\"" + call[1] + "\"",
                                    call[2].isEmpty() ? "" : "\"status\":\"" + call[2] + "\"")
                                .filter(field -> !field.isEmpty())
                                .collect(Collectors.joining(","))
                            + "},\"size\":"
                            + size
                            + "}"));
    request
        .timeout(java.time.Duration.ofSeconds(60))
        .header(
            "Cookie",
            cookie.getName()
                + "="
                + cookie.getValue()
                + "; XSRF-TOKEN="
                + AuthFlowSupport.CSRF_VALUE);
    long start = System.nanoTime();
    var response =
        http.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofByteArray());
    double elapsed = (System.nanoTime() - start) / 1e6;
    assertThat(response.statusCode()).as(String.join(" ", call)).isEqualTo(200);
    return elapsed;
  }

  private final StringBuilder viewCountRows =
      new StringBuilder("schema,form,view,status,found,first_ms,p50_ms,max_ms\n");

  private void viewCounts(String schema, boolean column) {
    for (String status : List.of(" AND t.status = 'TODO'", "")) {
      String scope = " FROM task t WHERE t.office_id = " + office + status;
      String latest =
          "WITH latest AS MATERIALIZED (SELECT DISTINCT ON (x.target_id) x.target_id,"
              + " x.to_membership_id AS member, x.actor_membership_id AS actor"
              + " FROM work_assignment_event x WHERE x.office_id = "
              + office
              + " AND x.target_type = 'TASK' AND x.action IN"
              + " ('ASSIGN','HANDOVER','RECALL','CLAIM') ORDER BY x.target_id, x.id DESC),"
              + " shared AS MATERIALIZED (SELECT DISTINCT s.target_id FROM work_share s"
              + " WHERE s.office_id = "
              + office
              + " AND s.target_type = 'TASK') ";
      String assigned =
          "SELECT count(*) FROM task t JOIN latest e ON e.target_id = t.id"
              + " AND e.member = t.assignee_membership_id AND e.actor <> e.member"
              + " WHERE t.office_id = "
              + office
              + status
              + " AND NOT EXISTS (SELECT FROM shared s WHERE s.target_id = t.id)";
      Map<String, Map<String, String>> forms = new java.util.LinkedHashMap<>();
      forms.put(
          "ASSIGNED",
          new java.util.LinkedHashMap<>(
              Map.of(
                  "row",
                  "SELECT count(*)" + scope + " AND NOT " + TASK_SHARED + " AND " + TASK_ASSIGNED,
                  "set",
                  latest + assigned)));
      forms.put(
          "PERSONAL",
          new java.util.LinkedHashMap<>(
              Map.of(
                  "row",
                  "SELECT count(*)"
                      + scope
                      + " AND NOT "
                      + TASK_SHARED
                      + " AND NOT ("
                      + TASK_ASSIGNED
                      + ")",
                  "set",
                  latest
                      + "SELECT (SELECT count(*)"
                      + scope
                      + ") - (SELECT count(*) FROM task t JOIN shared s ON s.target_id = t.id"
                      + " WHERE t.office_id = "
                      + office
                      + status
                      + ") - ("
                      + assigned
                      + ")")));
      if (column) {
        for (var view : forms.entrySet()) {
          view.getValue().clear();
          view.getValue()
              .put(
                  "column",
                  "SELECT count(*)" + scope + " AND t.probe_view = '" + view.getKey() + "'");
        }
      }
      for (var view : forms.entrySet()) {
        for (var form : view.getValue().entrySet()) {
          cold();
          long start = System.nanoTime();
          long found = jdbc.queryForObject(form.getValue(), Long.class);
          double first = (System.nanoTime() - start) / 1e6;
          Long before =
              viewTotals.putIfAbsent(view.getKey() + (status.isEmpty() ? "-ALL" : "-TODO"), found);
          assertThat(before == null ? found : before).isEqualTo(found);
          List<Double> times = new ArrayList<>();
          for (int i = 0; i < 12; i++) {
            start = System.nanoTime();
            jdbc.queryForObject(form.getValue(), Long.class);
            if (i >= 2) {
              times.add((System.nanoTime() - start) / 1e6);
            }
          }
          Collections.sort(times);
          viewCountRows.append(
              String.format(
                  "%s,%s,%s,%s,%d,%.1f,%.1f,%.1f%n",
                  schema,
                  form.getKey(),
                  view.getKey(),
                  status.isEmpty() ? "ALL" : "TODO",
                  found,
                  first,
                  times.get(5),
                  times.getLast()));
          viewPlans
              .append("== ")
              .append(String.join(" ", schema, form.getKey(), view.getKey(), status))
              .append('\n')
              .append(
                  String.join(
                      "\n",
                      jdbc.queryForList(
                          "EXPLAIN (ANALYZE, BUFFERS) " + form.getValue(), String.class)))
              .append("\n\n");
          PerfReport.write("probe-task-view-counts.csv", viewCountRows.toString());
          PerfReport.write("probe-task-view-plans.txt", viewPlans.toString());
        }
      }
    }
  }

  private final Map<String, Long> viewTotals = new TreeMap<>();
  private final StringBuilder viewPlans = new StringBuilder();

  private static final List<String> V154 =
      List.of(
          "ix_task_office_marked_todo",
          "ix_task_office_recontact_todo",
          "ix_task_assignee_marked_todo",
          "ix_task_office_high_todo",
          "ix_task_assignee_todo",
          "ix_task_customer_recontact_todo");
  private static final List<String> MANAGER_CUSTOMERS =
      List.of(
          "ix_customer_office_manager_updated",
          "ix_customer_office_manager_archived",
          "ix_customer_office_manager_created",
          "ix_customer_office_manager_created_archived");

  private void writeCosts() {
    unlimited(
        "UPDATE task SET importance = CASE WHEN id % 20 = 0 THEN 1 ELSE 2 END,"
            + " task_kind = CASE WHEN id % 7 = 0 THEN 'RECONTACT' END");
    unlimited("VACUUM (FULL, ANALYZE) task");
    long firstCustomer =
        jdbc.queryForObject(
            "SELECT first_customer_id FROM perf_seed_office WHERE office_id = ?",
            Long.class,
            office);
    List<String> built = new ArrayList<>(V154);
    built.addAll(MANAGER_CUSTOMERS);
    built.addAll(
        List.of(
            "ix_work_share_office_task",
            "ix_visit_coordination_manager_status",
            "ix_visit_coordination_visit_cover",
            "ix_task_related_property"));
    StringBuilder builds = new StringBuilder("step,ms,bytes\n");
    for (String index : built) {
      String definition =
          jdbc.queryForObject(
              "SELECT pg_get_indexdef(to_regclass(?))", String.class, "public." + index);
      cold();
      long start = System.nanoTime();
      unlimited(
          definition.replaceFirst("CREATE INDEX \\w+", "CREATE INDEX CONCURRENTLY probe_build"));
      builds.append(
          String.format(
              "%s,%.0f,%d%n", index, (System.nanoTime() - start) / 1e6, size("probe_build")));
      unlimited("DROP INDEX CONCURRENTLY probe_build");
    }
    for (String check : List.of("task_task_kind_check", "task_importance_check")) {
      String definition =
          jdbc.queryForObject(
                  "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?"
                      + " AND conrelid = 'public.task'::regclass",
                  String.class,
                  check)
              .replace(" NOT VALID", "");
      unlimited("ALTER TABLE task DROP CONSTRAINT " + check);
      unlimited("ALTER TABLE task ADD CONSTRAINT " + check + " " + definition + " NOT VALID");
      cold();
      long start = System.nanoTime();
      unlimited("ALTER TABLE task VALIDATE CONSTRAINT " + check);
      builds.append(String.format("%s,%.0f,0%n", check, (System.nanoTime() - start) / 1e6));
    }
    PerfReport.write("probe-write-builds.csv", builds.toString());

    Map<String, List<String>> tasks = new java.util.LinkedHashMap<>();
    tasks.put("before", List.of());
    tasks.put("v154", V154);
    List<String> both = new ArrayList<>(V154);
    both.add("ix_task_related_property");
    tasks.put("v154+v169", both);
    Map<String, List<String>> visits = new java.util.LinkedHashMap<>();
    visits.put("before", List.of());
    visits.put("v151", List.of("ix_visit_coordination_manager_status"));
    visits.put("v169", List.of("ix_visit_coordination_visit_cover"));
    visits.put(
        "v151+v169",
        List.of("ix_visit_coordination_manager_status", "ix_visit_coordination_visit_cover"));
    Long[] properties =
        jdbc.queryForList(
                "SELECT id FROM property WHERE office_id = ? ORDER BY hashint8(id) LIMIT 200",
                Long.class,
                office)
            .toArray(Long[]::new);
    Long[] plainTasks =
        jdbc.queryForList(
                "SELECT t.id FROM task t WHERE t.office_id = ? AND NOT EXISTS (SELECT FROM"
                    + " work_share w WHERE w.target_type = 'TASK' AND w.target_id = t.id)"
                    + " ORDER BY hashint8(t.id) LIMIT 2000",
                Long.class,
                office)
            .toArray(Long[]::new);
    StringBuilder rows =
        new StringBuilder("operation,variant,block,rows,avg_ms,p50_ms,p95_ms,wal_bytes\n");
    alternate("task", tasks, (variant, block) -> taskCosts(rows, variant, block, properties));
    alternate(
        "visit_coordination",
        visits,
        (variant, block) -> visitCosts(rows, variant, block, firstCustomer));
    alternate(
        "customer",
        new java.util.LinkedHashMap<>(Map.of("before", List.of(), "v151", MANAGER_CUSTOMERS)),
        (variant, block) -> customerCosts(rows, variant, block));
    alternate(
        "work_share",
        new java.util.LinkedHashMap<>(
            Map.of("before", List.of(), "v154", List.of("ix_work_share_office_task"))),
        (variant, block) -> {
          timed(
              rows,
              "share-insert",
              variant,
              block,
              i ->
                  jdbc.update(
                      "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
                          + " shared_by_membership_id, created_at)"
                          + " VALUES (?, 'TASK', ?, ?, ?, now())",
                      office,
                      plainTasks[i],
                      firstMember + 1,
                      firstMember));
          timed(
              rows,
              "share-delete",
              variant,
              block,
              i ->
                  jdbc.update(
                      "DELETE FROM work_share WHERE target_type = 'TASK' AND target_id = ?"
                          + " AND membership_id = ?",
                      plainTasks[i],
                      firstMember + 1));
        });
  }

  private interface Costs {
    void run(String variant, int block);
  }

  private void alternate(String table, Map<String, List<String>> variants, Costs costs) {
    List<String> order = new ArrayList<>(variants.keySet());
    Collections.sort(order);
    List<String> all =
        variants.values().stream().flatMap(List::stream).distinct().collect(Collectors.toList());
    for (int block = 1; block <= 8; block++) {
      if (block == 5) {
        Collections.reverse(order);
      }
      Collections.rotate(order, 1);
      for (String variant : order) {
        for (String index : all) {
          boolean on = variants.get(variant).contains(index);
          assertThat(
                  jdbc.update(
                      "UPDATE pg_catalog.pg_index SET indisvalid = ?, indisready = ?,"
                          + " indislive = ? WHERE indexrelid = to_regclass(?)",
                      on,
                      on,
                      on,
                      "public." + index))
              .isEqualTo(1);
        }
        jdbc.execute("ALTER TABLE " + table + " SET (autovacuum_enabled = false)");
        jdbc.execute("CHECKPOINT");
        costs.run(variant, block);
      }
    }
  }

  private void taskCosts(StringBuilder rows, String variant, int block, Long[] properties) {
    String insert =
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date,"
            + " related_property_id, status, importance, created_at, updated_at)"
            + " VALUES (?, ?, ?, current_date + ?::int, ?, 'TODO', ?, now(), now()) RETURNING id";
    String edit =
        "UPDATE task SET due_date = due_date + 1, updated_at = now(), version = version + 1"
            + " WHERE id = ?";
    String done =
        "UPDATE task SET status = 'DONE', completed_at = now(), updated_at = now(),"
            + " version = version + 1 WHERE id = ?";
    List<Long> plain = new ArrayList<>();
    List<Long> linked = new ArrayList<>();
    timed(rows, "task-insert", variant, block, i -> plain.add(addTask(insert, i, null, 2)));
    timed(rows, "task-insert-high", variant, block, i -> addTask(insert, i, null, 1));
    timed(
        rows,
        "task-insert-property",
        variant,
        block,
        i -> linked.add(addTask(insert, i, properties[i % properties.length], 2)));
    timed(rows, "task-edit", variant, block, i -> jdbc.update(edit, plain.get(i)));
    timed(
        rows,
        "task-recontact",
        variant,
        block,
        i ->
            jdbc.update(
                "UPDATE task SET task_kind = 'RECONTACT', importance = 1, updated_at = now(),"
                    + " version = version + 1 WHERE id = ?",
                plain.get(i)));
    timed(rows, "task-complete", variant, block, i -> jdbc.update(done, plain.get(i)));
    timed(rows, "task-complete-property", variant, block, i -> jdbc.update(done, linked.get(i)));
    timed(
        rows,
        "task-insert-100-rows",
        variant,
        block,
        20,
        i ->
            jdbc.update(
                "INSERT INTO task (office_id, title, assignee_membership_id, due_date,"
                    + " status, importance, created_at, updated_at) SELECT ?, '묶음 ' || g,"
                    + " ? + g % 6, current_date + g % 60, 'TODO', 2, now(), now()"
                    + " FROM generate_series(1, 100) g",
                office, firstMember));
    PerfReport.write("probe-write-costs.csv", rows.toString());
  }

  private void visitCosts(StringBuilder rows, String variant, int block, long firstCustomer) {
    List<Long> ids = new ArrayList<>();
    timed(
        rows,
        "visit-insert",
        variant,
        block,
        i ->
            ids.add(
                jdbc.queryForObject(
                    "INSERT INTO visit_coordination (office_id, customer_id,"
                        + " manager_membership_id, status, period_start_date, period_end_date)"
                        + " VALUES (?, ?, ?, 'TIME_COLLECTING', current_date, current_date + 7)"
                        + " RETURNING id",
                    Long.class,
                    office,
                    firstCustomer + i * 997L,
                    firstMember + i % 4)));
    timed(
        rows,
        "visit-status",
        variant,
        block,
        i ->
            jdbc.update(
                "UPDATE visit_coordination SET status = 'COORDINATABLE', updated_at = now()"
                    + " WHERE id = ?",
                ids.get(i)));
    PerfReport.write("probe-write-costs.csv", rows.toString());
  }

  private void customerCosts(StringBuilder rows, String variant, int block) {
    List<Long> ids = new ArrayList<>();
    timed(
        rows,
        "customer-insert",
        variant,
        block,
        i ->
            ids.add(
                jdbc.queryForObject(
                    "INSERT INTO customer (office_id, name, managing_membership_id, data_source,"
                        + " data_purpose, retention_until, phone) VALUES (?, ?, ?, '직접 입력',"
                        + " '상담', now() + interval '1 year', ?) RETURNING id",
                    Long.class,
                    office,
                    "쓰기 측정 " + i,
                    firstMember + i % 4,
                    String.format("010-7%03d-%04d", block, i))));
    timed(
        rows,
        "customer-edit",
        variant,
        block,
        i -> jdbc.update("UPDATE customer SET updated_at = now() WHERE id = ?", ids.get(i)));
    PerfReport.write("probe-write-costs.csv", rows.toString());
  }

  private long addTask(String insert, int i, Long property, int importance) {
    return jdbc.queryForObject(
        insert,
        Long.class,
        office,
        "쓰기 측정 " + i,
        firstMember + i % 6,
        i % 60,
        property,
        importance);
  }

  private void timed(
      StringBuilder rows,
      String operation,
      String variant,
      int block,
      java.util.function.IntConsumer work) {
    timed(rows, operation, variant, block, 100, work);
  }

  private void timed(
      StringBuilder rows,
      String operation,
      String variant,
      int block,
      int count,
      java.util.function.IntConsumer work) {
    long wal = wal();
    List<Double> times = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      long start = System.nanoTime();
      work.accept(i);
      times.add((System.nanoTime() - start) / 1e6);
    }
    Collections.sort(times);
    rows.append(
        String.format(
            "%s,%s,%d,%d,%.2f,%.2f,%.2f,%d%n",
            operation,
            variant,
            block,
            count,
            times.stream().mapToDouble(d -> d).average().orElse(0),
            times.get(count / 2),
            times.get((int) (count * 0.95)),
            wal() - wal));
  }

  private void dayCounts() {
    String index = "ix_visit_schedule_item_office_start_active";
    StringBuilder rows = new StringBuilder("index,form,cache,round,ms,pages_read,days,bytes\n");
    for (String state : List.of("seeded", "fresh-90", "fresh-100")) {
      if (!state.equals("seeded")) {
        if (state.endsWith("100")) {
          jdbc.execute("ALTER INDEX " + index + " SET (fillfactor = 100)");
        }
        unlimited("REINDEX INDEX CONCURRENTLY " + index);
        unlimited("VACUUM (ANALYZE) visit_schedule_item");
      }
      for (int round = 1; round <= 5; round++) {
        for (String form : List.of("one", "parallel", "parallel-no-workers")) {
          cold();
          for (String cache : List.of("cold", "warm")) {
            jdbc.execute("SELECT pg_stat_statements_reset()");
            long start = System.nanoTime();
            int days = days(form, "").size();
            double elapsed = (System.nanoTime() - start) / 1e6;
            long pages =
                jdbc.queryForObject(
                    "SELECT coalesce(sum(shared_blks_read), 0)::bigint FROM pg_stat_statements"
                        + " WHERE query LIKE '%visit_schedule_item%'",
                    Long.class);
            rows.append(
                String.format(
                    "%s,%s,%s,%d,%.1f,%d,%d,%d%n",
                    state, form, cache, round, elapsed, pages, days, size(index)));
          }
        }
      }
      for (String form : List.of("one", "parallel")) {
        cold();
        PerfReport.write(
            "plans/days-" + state + "-" + form + ".txt",
            String.join("\n", days(form, "EXPLAIN (ANALYZE, BUFFERS) ")));
      }
      PerfReport.write("probe-day-counts.csv", rows.toString());
    }
  }

  private List<String> days(String form, String prefix) {
    YearMonth month = YearMonth.now(SEOUL);
    List<LocalDate> edges =
        form.equals("one")
            ? List.of(month.atDay(1), month.plusMonths(1).atDay(1))
            : List.of(
                month.atDay(1), month.atDay(11), month.atDay(21), month.plusMonths(1).atDay(1));
    List<String> parts = new ArrayList<>();
    for (int i = 1; i < edges.size(); i++) {
      parts.add(
          "(SELECT (scheduled_start_at AT TIME ZONE 'Asia/Seoul')::date AS day, count(*)"
              + " FROM visit_schedule_item WHERE office_id = "
              + office
              + " AND result <> 'CANCELLED' AND scheduled_start_at >= '"
              + edges.get(i - 1).atStartOfDay(SEOUL).toInstant()
              + "' AND scheduled_start_at < '"
              + edges.get(i).atStartOfDay(SEOUL).toInstant()
              + "' GROUP BY day)");
    }
    return jdbc.execute(
        (java.sql.Connection connection) -> {
          List<String> found = new ArrayList<>();
          connection.setAutoCommit(false);
          try (var statement = connection.createStatement()) {
            if (!form.equals("one")) {
              statement.execute("SET LOCAL parallel_setup_cost = 100");
              statement.execute("SET LOCAL min_parallel_index_scan_size = 0");
            }
            if (form.equals("parallel-no-workers")) {
              statement.execute("SET LOCAL max_parallel_workers = 0");
            }
            try (var result = statement.executeQuery(prefix + String.join(" UNION ALL ", parts))) {
              while (result.next()) {
                found.add(result.getString(1));
              }
            }
          } finally {
            connection.rollback();
            connection.setAutoCommit(true);
          }
          return found;
        });
  }

  private void partyNames() {
    String condition =
        " WHERE oo.property_id = ANY (?) AND oo.start_date <= current_date"
            + " AND (oo.end_date IS NULL OR oo.end_date >= current_date)";
    String before =
        "SELECT oo.property_id, cu.name FROM property_owner_occupant oo JOIN customer cu"
            + " ON cu.id = oo.customer_id AND cu.office_id = oo.office_id"
            + condition
            + " AND oo.role = 'OWNER' ORDER BY oo.start_date DESC, oo.id";
    String after =
        "SELECT oo.property_id, oo.role, COALESCE(visible.name, (SELECT cu.name FROM customer cu"
            + " WHERE cu.id = oo.customer_id AND cu.office_id = oo.office_id))"
            + " FROM property_owner_occupant oo LEFT JOIN customer visible ON visible.office_id = "
            + office
            + " AND visible.id = oo.customer_id AND visible.deleted_at IS NULL"
            + condition
            + " AND oo.office_id = "
            + office
            + " AND oo.role IN ('OWNER', 'OCCUPANT') ORDER BY oo.start_date DESC, oo.id";
    Long[] ids =
        jdbc.queryForList(
                "SELECT id FROM property WHERE office_id = ? AND deleted_at IS NULL"
                    + " AND registration_stage = 'ACTIVE' ORDER BY updated_at, id LIMIT 25",
                Long.class,
                office)
            .toArray(Long[]::new);
    StringBuilder rows = new StringBuilder("form,round,ms,pages_read,rows\n");
    for (int round = 1; round <= 5; round++) {
      for (String form : List.of("before-owner-25", "after-both-25", "after-both-13")) {
        Long[] part = form.endsWith("13") ? java.util.Arrays.copyOf(ids, 13) : ids;
        cold();
        jdbc.queryForObject("SELECT count(*) FROM office WHERE id = ?", Long.class, office);
        jdbc.execute("SELECT pg_stat_statements_reset()");
        long start = System.nanoTime();
        int found =
            jdbc.queryForList(form.startsWith("before") ? before : after, (Object) part).size();
        double elapsed = (System.nanoTime() - start) / 1e6;
        long pages =
            jdbc.queryForObject(
                "SELECT coalesce(sum(shared_blks_read), 0)::bigint FROM pg_stat_statements"
                    + " WHERE query LIKE 'SELECT oo.property_id%'",
                Long.class);
        rows.append(String.format("%s,%d,%.1f,%d,%d%n", form, round, elapsed, pages, found));
      }
    }
    PerfReport.write("probe-party-names.csv", rows.toString());
  }

  private void record(String target, String variant, int round, double latency) {
    record(target, variant, round, latency, Instant.now());
  }

  private void record(String target, String variant, int round, double latency, Instant at) {
    long pages = 0;
    double wait = 0;
    int queries = 0;
    for (var row :
        jdbc.queryForList(
            "SELECT query, calls, total_exec_time AS ms, shared_blks_read AS pages,"
                + " shared_blks_hit AS hits, shared_blk_read_time AS wait FROM pg_stat_statements"
                + " WHERE dbid = (SELECT oid FROM pg_database WHERE datname = current_database())"
                + " AND query NOT LIKE '%pg_stat_statements%' ORDER BY total_exec_time DESC")) {
      long read = ((Number) row.get("pages")).longValue();
      double waited = ((Number) row.get("wait")).doubleValue();
      pages += read;
      wait += waited;
      queries += ((Number) row.get("calls")).intValue();
      statements.append(
          String.format(
              "%s,%s,%d,%.2f,%d,%s,%.2f,%s,\"%s\"%n",
              target,
              variant,
              round,
              ((Number) row.get("ms")).doubleValue(),
              read,
              row.get("hits"),
              waited,
              row.get("calls"),
              row.get("query").toString().replaceAll("\\s+", " ").replace("\"", "'")));
    }
    requests.append(
        String.format(
            "%s,%s,%d,%.1f,%d,%.1f,%d,%s%n",
            target, variant, round, latency, pages, wait, queries, at));
    PerfReport.write("probe-requests.csv", requests.toString());
    PerfReport.write("probe-statements.csv", statements.toString());
  }

  private void enable(java.util.Collection<String> indexes, boolean on) {
    for (String index : indexes) {
      jdbc.update(
          "UPDATE pg_catalog.pg_index SET indisvalid = ? WHERE indexrelid = to_regclass(?)",
          on,
          "public." + index);
    }
    for (String table : TABLES) {
      jdbc.execute("ALTER TABLE " + table + " SET (autovacuum_enabled = false)");
    }
  }

  private void cold() {
    jdbc.execute("CHECKPOINT");
    jdbc.queryForObject(
        "SELECT count(*) FILTER (WHERE pg_buffercache_evict(b.bufferid)) FROM pg_buffercache b"
            + " JOIN pg_class c ON b.relfilenode = pg_relation_filenode(c.oid)"
            + " WHERE b.reldatabase = (SELECT oid FROM pg_database"
            + " WHERE datname = current_database()) AND c.relnamespace = 'public'::regnamespace",
        Long.class);
    try {
      int code =
          new ProcessBuilder("sudo", "sh", "-c", "sync; echo 3 > /proc/sys/vm/drop_caches")
              .inheritIO()
              .start()
              .waitFor();
      assertThat(code).isZero();
      Thread.sleep(200);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private void sharedTasks() throws Exception {
    long viewer = firstMember + 1;
    String before =
        new org.springframework.core.io.ClassPathResource("perf/calendar-task-counts-before.sql")
            .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    String after =
        ReflectionTestUtils.invokeMethod(
            HomeSummaryRepository.class, "calendarTaskCounts", null, false, viewer);
    StringBuilder rows = new StringBuilder("shared_tasks,form,round,ms,rows\n");
    for (int shared : List.of(0, 1, 200)) {
      jdbc.update("DELETE FROM work_share WHERE office_id = ? AND target_type = 'TASK'", office);
      jdbc.update(
          "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
              + " shared_by_membership_id, created_at)"
              + " SELECT ?, 'TASK', t.id, ?, t.assignee_membership_id, now() FROM task t"
              + " WHERE t.office_id = ? AND t.status = 'TODO' AND t.assignee_membership_id <> ?"
              + " AND t.due_date BETWEEN ? AND ? ORDER BY t.id LIMIT ?",
          office,
          firstMember + 2,
          office,
          viewer,
          YearMonth.now(SEOUL).atDay(1),
          YearMonth.now(SEOUL).atEndOfMonth(),
          shared);
      jdbc.execute("ANALYZE work_share");
      for (int round = 1; round <= 5; round++) {
        List<Object> first = null;
        for (String form : List.of("before", "after")) {
          cold();
          long start = System.nanoTime();
          List<Object> result = counts(form.equals("before") ? before : after, viewer);
          rows.append(
              String.format(
                  "%d,%s,%d,%.1f,%d%n",
                  shared, form, round, (System.nanoTime() - start) / 1e6, result.size()));
          if (first == null) {
            first = result;
          } else {
            assertThat(result).isEqualTo(first);
          }
        }
      }
      for (String form : List.of("before", "after")) {
        cold();
        PerfReport.write(
            "plans/shared-" + shared + "-" + form + ".txt",
            String.join(
                "\n",
                bind(
                        "EXPLAIN (ANALYZE, BUFFERS) " + (form.equals("before") ? before : after),
                        viewer)
                    .query(String.class)
                    .list()));
      }
      PerfReport.write("probe-shared-tasks.csv", rows.toString());
    }
  }

  private JdbcClient.StatementSpec bind(String sql, long viewer) {
    return client
        .sql(sql)
        .param("office", office)
        .param("taskViewer", viewer)
        .param("tasksFrom", YearMonth.now(SEOUL).atDay(1))
        .param("tasksTo", YearMonth.now(SEOUL).atEndOfMonth());
  }

  private List<Object> counts(String sql, long viewer) {
    return bind(sql, viewer)
        .query(
            (rs, row) ->
                (Object)
                    (rs.getObject("day") + "=" + rs.getLong(rs.getMetaData().getColumnCount())))
        .list()
        .stream()
        .sorted(java.util.Comparator.comparing(Object::toString))
        .collect(Collectors.toList());
  }

  private void precomputed() {
    unlimited(
        "CREATE TABLE probe_day_count AS SELECT office_id, day, sum(v) AS visits, sum(t) AS tasks"
            + " FROM (SELECT office_id, (scheduled_start_at AT TIME ZONE 'Asia/Seoul')::date AS day,"
            + " 1 AS v, 0 AS t FROM visit_schedule_item WHERE result <> 'CANCELLED' UNION ALL"
            + " SELECT office_id, due_date, 0, 1 FROM task WHERE status = 'TODO') s"
            + " GROUP BY office_id, day ORDER BY office_id, day");
    unlimited("ALTER TABLE probe_day_count ADD PRIMARY KEY (office_id, day)");
    unlimited(
        "CREATE TABLE probe_visit_card AS SELECT si.office_id, si.scheduled_start_at, si.id,"
            + " si.coordination_id, p.address, p.name AS property_name, c.name AS customer_name"
            + " FROM visit_schedule_item si JOIN visit_coordination vc ON vc.id = si.coordination_id"
            + " JOIN visit_candidate_property vcp ON vcp.id = si.candidate_property_id"
            + " LEFT JOIN property p ON p.id = vcp.property_id JOIN customer c"
            + " ON c.id = vc.customer_id WHERE si.result = 'SCHEDULED' AND vc.status <> 'CANCELLED'"
            + " ORDER BY si.office_id, si.scheduled_start_at, si.id");
    unlimited("CREATE INDEX ON probe_visit_card (office_id, scheduled_start_at, id)");
    unlimited("VACUUM (ANALYZE) probe_day_count, probe_visit_card");
    StringBuilder rows = new StringBuilder("read,round,ms\n");
    LocalDate today = LocalDate.now(SEOUL);
    for (int round = 1; round <= 5; round++) {
      cold();
      long start = System.nanoTime();
      jdbc.queryForList(
          "SELECT day, visits, tasks FROM probe_day_count WHERE office_id = ?"
              + " AND day BETWEEN ? AND ?",
          office,
          YearMonth.from(today).atDay(1),
          YearMonth.from(today).atEndOfMonth());
      rows.append(String.format("day-count,%d,%.1f%n", round, (System.nanoTime() - start) / 1e6));
      cold();
      start = System.nanoTime();
      jdbc.queryForList(
          "SELECT * FROM probe_visit_card WHERE office_id = ? AND scheduled_start_at >= ?"
              + " ORDER BY scheduled_start_at, id LIMIT 20",
          office,
          java.sql.Timestamp.from(today.atStartOfDay(SEOUL).toInstant()));
      rows.append(String.format("visit-card,%d,%.1f%n", round, (System.nanoTime() - start) / 1e6));
    }
    PerfReport.write("probe-precomputed.csv", rows.toString());
  }

  private void writes() {
    Map<String, String> updates =
        Map.of(
            "visit_schedule_item",
            "UPDATE visit_schedule_item SET scheduled_start_at = scheduled_start_at + interval '1"
                + " minute', scheduled_end_at = scheduled_end_at + interval '1 minute'"
                + " WHERE id = ?",
            "property_offer",
            "UPDATE property_offer SET sale_price = coalesce(sale_price, 0) + 1 WHERE id = ?",
            "property_owner_occupant",
            "UPDATE property_owner_occupant SET end_date = coalesce(end_date, current_date + 365)"
                + " + 1 WHERE id = ?",
            "visit_coordination",
            "UPDATE visit_coordination SET updated_at = now(), status = CASE status"
                + " WHEN 'TIME_COLLECTING' THEN 'COORDINATABLE' ELSE 'TIME_COLLECTING' END"
                + " WHERE id = ?");
    StringBuilder rows = new StringBuilder("table,indexes,block,rows,avg_ms,p95_ms,wal_bytes\n");
    for (int block = 1; block <= 8; block++) {
      boolean on = List.of(2, 3, 6, 7).contains(block);
      for (String index : SHIPPED.keySet()) {
        jdbc.update(
            "UPDATE pg_catalog.pg_index SET indisvalid = ?, indisready = ?"
                + " WHERE indexrelid = to_regclass(?)",
            on,
            on,
            "public." + index);
      }
      for (String table : TABLES) {
        jdbc.execute("ALTER TABLE " + table + " SET (autovacuum_enabled = false)");
      }
      for (var update : new TreeMap<>(updates).entrySet()) {
        List<Long> ids =
            jdbc.queryForList(
                "SELECT id FROM (SELECT id FROM "
                    + update.getKey()
                    + " WHERE id % 8 = ?"
                    + (update.getKey().equals("visit_coordination")
                        ? " AND status IN ('TIME_COLLECTING','COORDINATABLE')"
                        : "")
                    + " LIMIT 60000) s ORDER BY hashint8(id)"
                    + " LIMIT 400",
                Long.class,
                block - 1);
        jdbc.execute("CHECKPOINT");
        long wal = wal();
        List<Double> times = new ArrayList<>();
        for (Long id : ids) {
          long start = System.nanoTime();
          jdbc.update(update.getValue(), id);
          times.add((System.nanoTime() - start) / 1e6);
        }
        Collections.sort(times);
        rows.append(
            String.format(
                "%s,%s,%d,%d,%.2f,%.2f,%d%n",
                update.getKey(),
                on ? "with" : "without",
                block,
                times.size(),
                times.stream().mapToDouble(d -> d).average().orElse(0),
                times.isEmpty() ? 0 : times.get((int) (times.size() * 0.95)),
                wal() - wal));
        PerfReport.write("probe-writes.csv", rows.toString());
      }
    }
    for (String index : SHIPPED.keySet()) {
      unlimited("REINDEX INDEX CONCURRENTLY " + index);
    }
    unlimited("VACUUM (ANALYZE) " + String.join(", ", TABLES));
  }

  private void importLinks() {
    String index = "probe_import_link_property";
    jdbc.execute("ALTER TABLE import_record_link DROP CONSTRAINT import_record_link_batch_id_fkey");
    unlimited(
        "INSERT INTO import_record_link (batch_id, office_id, source_system, source_type,"
            + " source_id, target_entity_type, target_entity_id) SELECT 1 + (row_number() OVER"
            + " (ORDER BY id)) / 10000, office_id, 'PROBE', 'PROPERTY', 'SRC-' || id, 'PROPERTY', id"
            + " FROM property WHERE office_id = "
            + office);
    unlimited(
        "CREATE TABLE probe_job_item AS SELECT size AS job_id, p.id AS target_id,"
            + " 'PENDING'::varchar(20) AS result FROM (VALUES (100), (10000)) v(size)"
            + " CROSS JOIN LATERAL (SELECT id FROM property WHERE office_id = "
            + office
            + " ORDER BY hashint8(id) LIMIT v.size) p");
    unlimited("CREATE INDEX ON probe_job_item (job_id)");
    unlimited("VACUUM (ANALYZE) import_record_link, probe_job_item");
    String find =
        "SELECT l.target_entity_id, l.batch_id FROM probe_job_item i JOIN import_record_link l"
            + " ON l.target_entity_id = i.target_id WHERE i.job_id = ? AND i.result = 'PENDING'"
            + " AND l.office_id = ? AND l.source_type = 'PROPERTY'"
            + " AND l.target_entity_type = 'PROPERTY'";
    String one =
        "SELECT l.id FROM import_record_link l WHERE l.office_id = ? AND l.batch_id = ?"
            + " AND l.source_type = 'PROPERTY' AND l.target_entity_type = 'PROPERTY'"
            + " AND l.target_entity_id = ?";
    Map<String, Object> link =
        jdbc.queryForMap(
            "SELECT batch_id, target_entity_id FROM import_record_link WHERE office_id = ?"
                + " ORDER BY id OFFSET 505000 LIMIT 1",
            office);
    StringBuilder rows = new StringBuilder("indexed,read,cache,round,ms,rows\n");
    for (boolean indexed : List.of(false, true)) {
      if (indexed) {
        cold();
        long start = System.nanoTime();
        unlimited(
            "CREATE INDEX CONCURRENTLY "
                + index
                + " ON import_record_link (office_id, target_entity_id, batch_id)"
                + " WHERE target_entity_type = 'PROPERTY'");
        rows.append(
            String.format(
                "true,build,cold,1,%.0f,%d%n", (System.nanoTime() - start) / 1e6, size(index)));
        unlimited("ANALYZE import_record_link");
      }
      for (int round = 1; round <= 3; round++) {
        for (int size : List.of(100, 10000)) {
          cold();
          for (String cache : List.of("cold", "warm")) {
            long start = System.nanoTime();
            int found = jdbc.queryForList(find, size, office).size();
            rows.append(
                String.format(
                    "%s,job-%d,%s,%d,%.1f,%d%n",
                    indexed, size, cache, round, (System.nanoTime() - start) / 1e6, found));
          }
        }
        cold();
        for (String cache : List.of("cold", "warm")) {
          long start = System.nanoTime();
          int found =
              jdbc.queryForList(one, office, link.get("batch_id"), link.get("target_entity_id"))
                  .size();
          rows.append(
              String.format(
                  "%s,one-property,%s,%d,%.1f,%d%n",
                  indexed, cache, round, (System.nanoTime() - start) / 1e6, found));
        }
      }
      PerfReport.write("probe-import-links.csv", rows.toString());
    }
    for (int block = 1; block <= 8; block++) {
      boolean on = List.of(2, 3, 6, 7).contains(block);
      jdbc.update(
          "UPDATE pg_catalog.pg_index SET indisvalid = ?, indisready = ?"
              + " WHERE indexrelid = to_regclass(?)",
          on,
          on,
          "public." + index);
      jdbc.execute("ALTER TABLE import_record_link SET (autovacuum_enabled = false)");
      jdbc.execute("CHECKPOINT");
      long start = System.nanoTime();
      for (int i = 0; i < 400; i++) {
        jdbc.update(
            "INSERT INTO import_record_link (batch_id, office_id, source_system, source_type,"
                + " source_id, target_entity_type, target_entity_id)"
                + " VALUES (?, ?, 'PROBE', 'PROPERTY', ?, 'PROPERTY', ?)",
            1000 + block,
            office,
            "NEW-" + block + "-" + i,
            100_000_000L + block * 1000L + i);
      }
      rows.append(
          String.format(
              "%s,insert-one,warm,%d,%.2f,400%n",
              on, block, (System.nanoTime() - start) / 1e6 / 400));
      PerfReport.write("probe-import-links.csv", rows.toString());
    }
  }

  private void propertyTasks() {
    String index = "probe_task_property";
    unlimited(
        "UPDATE task t SET related_property_id = p.id FROM (SELECT id, row_number() OVER (ORDER BY"
            + " hashint8(id)) AS n FROM property WHERE office_id = "
            + office
            + ") p, (SELECT id, row_number() OVER (ORDER BY id) AS n FROM task WHERE office_id = "
            + office
            + " AND id % 5 = 0) k WHERE k.id = t.id AND p.n = k.n");
    unlimited("VACUUM (ANALYZE) task");
    long property =
        jdbc.queryForObject(
            "SELECT related_property_id FROM task WHERE related_property_id IS NOT NULL"
                + " ORDER BY id OFFSET 50000 LIMIT 1",
            Long.class);
    StringBuilder rows = new StringBuilder("indexed,read,cache,round,ms,rows\n");
    for (boolean indexed : List.of(false, true)) {
      if (indexed) {
        cold();
        long start = System.nanoTime();
        unlimited(
            "CREATE INDEX CONCURRENTLY "
                + index
                + " ON task (related_property_id) WHERE related_property_id IS NOT NULL");
        rows.append(
            String.format(
                "true,build,cold,1,%.0f,%d%n", (System.nanoTime() - start) / 1e6, size(index)));
      }
      for (int round = 1; round <= 3; round++) {
        cold();
        for (String cache : List.of("cold", "warm")) {
          long start = System.nanoTime();
          int found =
              jdbc.queryForList("SELECT id FROM task WHERE related_property_id = ?", property)
                  .size();
          rows.append(
              String.format(
                  "%s,one-property,%s,%d,%.1f,%d%n",
                  indexed, cache, round, (System.nanoTime() - start) / 1e6, found));
        }
      }
      PerfReport.write("probe-property-tasks.csv", rows.toString());
    }
  }

  private long wal() {
    return jdbc.queryForObject(
        "SELECT (pg_current_wal_insert_lsn() - '0/0'::pg_lsn)::bigint", Long.class);
  }
}
