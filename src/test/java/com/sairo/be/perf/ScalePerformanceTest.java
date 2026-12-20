package com.sairo.be.perf;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.sairo.be.domain.migration.service.AsyncImportJobExecutor;
import com.sairo.be.domain.migration.service.ImportJobExecutor;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.domain.settlement.repository.SettlementMetricRepository;
import com.sairo.be.domain.settlement.service.SettlementPeriods;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.PublicLinkTokenGenerator;
import com.sairo.be.global.web.TraceIdFilter;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.SessionTestSupport;
import com.sairo.be.support.SpreadsheetFixtures;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import javax.sql.DataSource;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.session.SessionRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@PerfTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SuppressWarnings({"rawtypes", "unchecked"})
class ScalePerformanceTest {

  private static final int ITERATIONS = intEnv("PERF_ITERATIONS", 30);
  private static final int BUDGET_SECONDS = intEnv("PERF_BUDGET_SECONDS", 45);
  private static final int IMPORT_ROWS = intEnv("PERF_IMPORT_ROWS", 10_000);
  private static final double LIST_P95_LIMIT_MS = 300;
  private static final double SEARCH_P95_LIMIT_MS = 500;
  private static final java.util.Set<String> LIST_PARAMS =
      java.util.Set.of(
          "page",
          "size",
          "sort",
          "archived",
          "todayVisitLimit",
          "visitLimit",
          "visitOffset",
          "date",
          "unreadOnly");
  private static final double AGGREGATE_P95_LIMIT_MS = 1000;
  private static final long IMPORT_EXPORT_LIMIT_SECONDS = 300;
  private static final long HEAP_LIMIT_BYTES = 1024L * 1024 * 1024;

  private record Api(
      String name,
      String category,
      int expectedStatus,
      Function<Integer, MockHttpServletRequestBuilder> request) {}

  private record Fixture(
      long largeOffice,
      long midOffice,
      long largeFirstMember,
      long midFirstMember,
      long largeOwnerUser,
      long midAgentUser,
      long hotCoordination,
      int approverLinks) {}

  @Autowired MockMvc mockMvc;
  @Autowired JdbcTemplate jdbc;
  @Autowired SettlementMetricRepository settlementMetrics;
  @Autowired DataSource dataSource;
  @Autowired org.springframework.context.ApplicationContext applicationContext;
  @Autowired SessionRepository sessionRepository;
  @Autowired PublicLinkTokenGenerator tokenGenerator;
  @Autowired InMemoryObjectStorage objectStorage;
  @Autowired ImportJobExecutor importJobExecutor;
  @LocalServerPort int httpPort;
  private final HttpClient http =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .connectTimeout(Duration.ofSeconds(5))
          .build();

  private static Fixture fixture;
  private static Cookie ownerLarge;
  private static final java.util.Queue<String> PREVIEW_ATTEMPTS =
      new java.util.concurrent.ConcurrentLinkedQueue<>();
  private static final java.util.Queue<String> IMPORT_STEPS =
      new java.util.concurrent.ConcurrentLinkedQueue<>();
  private static final java.util.Queue<String> IMPORT_COMPLETION_POLLS =
      new java.util.concurrent.ConcurrentLinkedQueue<>();
  private static final java.util.Queue<String> IMPORT_VERIFICATIONS =
      new java.util.concurrent.ConcurrentLinkedQueue<>();
  private static final long IMPORT_STEP_LIMIT_MS = 15_000;
  private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(25);
  private static final ObjectMapper IMPORT_JSON = new ObjectMapper();
  private static volatile long mixedBegan;
  private static Cookie deputyLarge;
  private static Cookie ownerMid;
  private static Cookie agentMid;
  private static int failures;

  private static int intEnv(String name, int fallback) {
    String value = System.getenv(name);
    return value == null || value.isBlank() ? fallback : Integer.parseInt(value.strip());
  }

  private static String env(String name, String fallback) {
    String value = System.getenv(name);
    return value == null || value.isBlank() ? fallback : value.strip();
  }

  private void guard(String phase, ThrowingRunnable body) {
    if (!phase.equals("seed") && fixture == null) {
      PerfReport.line("구간 `" + phase + "`은 시드 실패로 건너뜀");
      return;
    }
    try {
      body.run();
    } catch (Throwable e) {
      failures++;
      PerfReport.line(
          "\n구간 `" + phase + "` 실패: " + e.getClass().getSimpleName() + " " + e.getMessage());
      e.printStackTrace();
    }
  }

  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  @Test
  @Order(1)
  void seed() {
    guard(
        "seed",
        () -> {
          PerfReport.section("시험 환경");
          PerfReport.line(
              "- 적용된 마이그레이션 최대 버전: "
                  + jdbc.queryForObject(
                      "SELECT max(version::int) FROM flyway_schema_history WHERE success",
                      String.class));
          PerfReport.line("- JVM 힙 한도: " + Runtime.getRuntime().maxMemory() / (1024 * 1024) + "MB");
          PerfReport.line("- 반복 횟수 상한 " + ITERATIONS + "회, 시나리오당 시간 상한 " + BUDGET_SECONDS + "초");
          boolean seeded =
              Boolean.TRUE.equals(
                  jdbc.queryForObject(
                      "SELECT to_regclass('public.perf_seed_office') IS NOT NULL", Boolean.class));
          long start = System.nanoTime();
          if (!seeded) {
            String sql =
                new String(
                        new org.springframework.core.io.ClassPathResource("perf/seed.sql")
                            .getInputStream()
                            .readAllBytes(),
                        StandardCharsets.UTF_8)
                    .replace("@@LARGE_PROPERTIES@@", env("PERF_LARGE_PROPERTIES", "100000"))
                    .replace("@@LARGE_CUSTOMERS@@", env("PERF_LARGE_CUSTOMERS", "100000"))
                    .replace("@@MID_OFFICES@@", env("PERF_MID_OFFICES", "10"))
                    .replace("@@GENERAL_OFFICES@@", phaseCoverageEnabled() ? "1" : "0")
                    .replace("@@MID_PROPERTIES@@", env("PERF_MID_PROPERTIES", "10000"))
                    .replace("@@MID_CUSTOMERS@@", env("PERF_MID_CUSTOMERS", "10000"))
                    .replace("@@APPROVER_LINKS@@", env("PERF_APPROVER_LINKS", "60"))
                    .replace("@@REQUESTS_PER_LINK@@", env("PERF_REQUESTS_PER_LINK", "30"));
            try (var connection = dataSource.getConnection()) {
              connection.setAutoCommit(false);
              try (var statement = connection.createStatement()) {
                statement.execute("SET LOCAL statement_timeout = 0");
              }
              try {
                ScriptUtils.executeSqlScript(
                    connection,
                    new EncodedResource(
                        new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)), "UTF-8"));
                connection.commit();
              } catch (RuntimeException e) {
                connection.rollback();
                throw e;
              }
            }
          }
          long seedMillis = (System.nanoTime() - start) / 1_000_000;
          createApproverLinks();
          try (var connection = dataSource.getConnection();
              var statement = connection.createStatement()) {
            connection.setAutoCommit(true);
            statement.execute("SET statement_timeout = 0");
            statement.execute("VACUUM ANALYZE");
            statement.execute("RESET statement_timeout");
          }
          PerfReport.line(
              seeded ? "- 시드는 이미 적용되어 있어 건너뜀" : "- 시드 생성 시간: " + seedMillis / 1000 + "초");
          PerfReport.line("\n| 표 | 행 수 | 크기 |\n|---|---|---|");
          for (String table :
              List.of(
                  "property",
                  "property_offer",
                  "property_owner_occupant",
                  "customer",
                  "customer_merge_log",
                  "customer_consultation",
                  "entity_lifecycle_event",
                  "visit_coordination",
                  "visit_schedule_item",
                  "visit_request",
                  "contract",
                  "contract_fee_transaction",
                  "task")) {
            PerfReport.line(
                "| "
                    + table
                    + " | "
                    + jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class)
                    + " | "
                    + jdbc.queryForObject(
                        "SELECT pg_size_pretty(pg_total_relation_size('" + table + "'))",
                        String.class)
                    + " |");
          }
          loadFixture();
        });
  }

  private void createApproverLinks() {
    List<Long> approvals =
        jdbc.queryForList(
            "SELECT a.id FROM property_access_approval a JOIN perf_seed_hot h ON h.property_id ="
                + " a.property_id ORDER BY h.idx",
            Long.class);
    long member =
        jdbc.queryForObject(
            "SELECT first_member_id FROM perf_seed_office WHERE kind = 'LARGE'", Long.class);
    int index = 0;
    for (Long approval : approvals) {
      index++;
      Integer existing =
          jdbc.queryForObject(
              "SELECT count(*) FROM visit_approver_property_link WHERE approval_id = ?",
              Integer.class,
              approval);
      if (existing != null && existing > 0) {
        continue;
      }
      jdbc.update(
          "INSERT INTO visit_approver_property_link (approval_id, token_hash,"
              + " issued_by_membership_id, expires_at, retention_until) VALUES (?, ?, ?, now() +"
              + " interval '30 days', current_date + 365)",
          approval,
          tokenGenerator.hash("perf-approver-token-" + index),
          member);
    }
  }

  private void loadFixture() {
    Map<String, Object> large =
        jdbc.queryForMap(
            "SELECT office_id, first_member_id FROM perf_seed_office WHERE kind = 'LARGE'");
    Map<String, Object> mid =
        jdbc.queryForMap(
            "SELECT office_id, first_member_id FROM perf_seed_office WHERE kind = 'MID' ORDER BY"
                + " office_id LIMIT 1");
    long largeOffice = ((Number) large.get("office_id")).longValue();
    long midOffice = ((Number) mid.get("office_id")).longValue();
    long largeFirst = ((Number) large.get("first_member_id")).longValue();
    long midFirst = ((Number) mid.get("first_member_id")).longValue();
    long ownerUser =
        jdbc.queryForObject(
            "SELECT user_id FROM office_membership WHERE id = ?", Long.class, largeFirst);
    long midAgentUser =
        jdbc.queryForObject(
            "SELECT user_id FROM office_membership WHERE id = ?", Long.class, midFirst + 1);
    long deputyUser =
        jdbc.queryForObject(
            "SELECT user_id FROM office_membership WHERE id = ?", Long.class, largeFirst + 4);
    long midOwnerUser =
        jdbc.queryForObject(
            "SELECT user_id FROM office_membership WHERE id = ?", Long.class, midFirst);
    Long hot =
        jdbc.queryForObject(
            "SELECT coordination_id FROM perf_seed_hot_coordination LIMIT 1", Long.class);
    int links =
        jdbc.queryForObject("SELECT count(*) FROM visit_approver_property_link", Integer.class);
    fixture =
        new Fixture(
            largeOffice,
            midOffice,
            largeFirst,
            midFirst,
            ownerUser,
            midAgentUser,
            hot == null ? -1 : hot,
            links);
    SessionTestSupport sessions = new SessionTestSupport(sessionRepository);
    ownerLarge = cookie(sessions, ownerUser, largeFirst, largeOffice, StaffRole.OWNER);
    deputyLarge = cookie(sessions, deputyUser, largeFirst + 4, largeOffice, StaffRole.DEPUTY);
    ownerMid = cookie(sessions, midOwnerUser, midFirst, midOffice, StaffRole.OWNER);
    agentMid = cookie(sessions, midAgentUser, midFirst + 1, midOffice, StaffRole.AGENT);
  }

  private static Cookie cookie(
      SessionTestSupport sessions, long userId, long membershipId, long officeId, StaffRole role) {
    StaffPrincipal principal = new StaffPrincipal(userId, membershipId, officeId, "시험회원", role);
    return sessions.cookie(sessions.createMemberSession(principal, Instant.now(), Instant.now()));
  }

  private static MockHttpServletRequestBuilder as(String url, Cookie cookie) {
    return get(url).cookie(cookie);
  }

  private static RequestPostProcessor remote(String address) {
    return request -> {
      request.setRemoteAddr(address);
      return request;
    };
  }

  private List<Api> apis() {
    YearMonth now = YearMonth.now(ZoneId.of("Asia/Seoul"));
    List<Api> list = new ArrayList<>();
    String L = "LIST";
    String A = "AGGREGATE";
    list.add(new Api("property.list.default", L, 200, i -> as("/api/properties", ownerLarge)));
    list.add(
        new Api("property.list.size100", L, 200, i -> as("/api/properties?size=100", ownerLarge)));
    list.add(
        new Api("property.list.page40", L, 200, i -> as("/api/properties?page=40", ownerLarge)));
    list.add(
        new Api(
            "property.list.page3000", L, 200, i -> as("/api/properties?page=3000", ownerLarge)));
    list.add(
        new Api(
            "property.list.keyword-name",
            L,
            200,
            i ->
                as(
                    "/api/properties?keyword="
                        + enc("매물 " + fixture.largeOffice + "-" + (4000 + i)),
                    ownerLarge)));
    list.add(
        new Api(
            "property.list.keyword-address",
            L,
            200,
            i -> as("/api/properties?keyword=" + enc("로 " + (100 + i) + "번지"), ownerLarge)));
    list.add(
        new Api(
            "property.list.keyword-owner",
            L,
            200,
            i -> as("/api/properties?keyword=" + enc("가상고객 " + (100 + i)), ownerLarge)));
    list.add(
        new Api(
            "property.list.deal-price",
            L,
            200,
            i ->
                as(
                    "/api/properties?dealType=JEONSE&priceMin=100000000&priceMax=1000000000",
                    ownerLarge)));
    list.add(
        new Api(
            "property.list.area",
            L,
            200,
            i -> as("/api/properties?areaType=EXCLUSIVE&areaMin=30&areaMax=60", ownerLarge)));
    list.add(
        new Api(
            "property.list.manager",
            L,
            200,
            i ->
                as(
                    "/api/properties?managingMembershipId=" + (fixture.largeFirstMember + 1),
                    ownerLarge)));
    list.add(
        new Api(
            "property.list.draft",
            L,
            200,
            i -> as("/api/properties?registrationStage=DRAFT", ownerLarge)));
    list.add(
        new Api(
            "property.list.archived",
            L,
            200,
            i -> as("/api/properties?archived=true", ownerLarge)));
    list.add(
        new Api(
            "property.duplicate-check",
            L,
            200,
            i ->
                as(
                    "/api/properties/duplicate-check?address="
                        + enc("가상시 가상구 가상로 " + (500 + i) + "번지"),
                    ownerLarge)));
    list.add(new Api("customer.list.default", L, 200, i -> as("/api/customers", ownerLarge)));
    list.add(
        new Api("customer.list.page3000", L, 200, i -> as("/api/customers?page=3000", ownerLarge)));
    list.add(
        new Api(
            "customer.list.keyword-name",
            L,
            200,
            i -> as("/api/customers?keyword=" + enc("가상고객 " + (100 + i)), ownerLarge)));
    list.add(
        new Api(
            "customer.list.keyword-phone",
            L,
            200,
            i ->
                as(
                    "/api/customers?keyword=" + enc("000-0001-" + String.format("%04d", 100 + i)),
                    ownerLarge)));
    list.add(
        new Api(
            "customer.list.role-owner", L, 200, i -> as("/api/customers?role=OWNER", ownerLarge)));
    list.add(
        new Api(
            "customer.list.role-demand",
            L,
            200,
            i -> as("/api/customers?role=DEMAND", ownerLarge)));
    list.add(
        new Api(
            "customer.list.role-other", L, 200, i -> as("/api/customers?role=OTHER", ownerLarge)));
    list.add(
        new Api(
            "customer.list.archived", L, 200, i -> as("/api/customers?archived=true", ownerLarge)));
    list.add(
        new Api(
            "customer.duplicate-candidates",
            L,
            200,
            i ->
                as(
                    "/api/customers/duplicate-candidates?name="
                        + enc("가상고객 " + (200 + i))
                        + "&phone="
                        + enc("000-0000-" + String.format("%04d", 200 + i)),
                    ownerLarge)));
    list.add(new Api("home.owner", L, 200, i -> as("/api/home", ownerLarge)));
    list.add(new Api("home.deputy", L, 200, i -> as("/api/home", deputyLarge)));
    list.add(new Api("settlement.list", A, 200, i -> as("/api/settlements", ownerLarge)));
    list.add(new Api("settlement.current", A, 200, i -> as("/api/settlements/" + now, ownerLarge)));
    list.add(
        new Api(
            "settlement.prev1",
            A,
            200,
            i -> as("/api/settlements/" + now.minusMonths(1), ownerLarge)));
    list.add(
        new Api(
            "settlement.prev6",
            A,
            200,
            i -> as("/api/settlements/" + now.minusMonths(6), ownerLarge)));
    list.add(
        new Api(
            "settlement.details.contract",
            A,
            200,
            i ->
                as(
                    "/api/settlements/"
                        + now.minusMonths(2)
                        + "/details?metric=contractSignedCount",
                    ownerLarge)));
    list.add(
        new Api(
            "settlement.details.property",
            A,
            200,
            i -> as("/api/settlements/" + now + "/details?metric=propertyCountTotal", ownerLarge)));
    list.add(new Api("visit.list", L, 200, i -> as("/api/visit-coordinations", ownerLarge)));
    list.add(
        new Api(
            "visit.list.confirmed",
            L,
            200,
            i -> as("/api/visit-coordinations?status=CONFIRMED", ownerLarge)));
    list.add(
        new Api(
            "visit.conflicts",
            L,
            200,
            i ->
                as(
                    "/api/visit-coordinations/" + fixture.hotCoordination + "/schedule/conflicts",
                    ownerLarge)));
    list.add(
        new Api(
            "approver.requests",
            L,
            200,
            i ->
                get("/api/public/approver-property-links/perf-approver-token-"
                        + (1 + i % Math.max(1, fixture.approverLinks))
                        + "/visit-requests")
                    .with(remote("10.20." + (i / 250) + "." + (i % 250)))));
    list.add(new Api("mid.property.list", L, 200, i -> as("/api/properties", ownerMid)));
    list.add(
        new Api(
            "mid.property.keyword",
            L,
            200,
            i ->
                as(
                    "/api/properties?keyword=" + enc("매물 " + fixture.midOffice + "-" + (400 + i)),
                    ownerMid)));
    list.add(new Api("mid.customer.list", L, 200, i -> as("/api/customers", agentMid)));
    list.add(
        new Api(
            "mid.customer.keyword",
            L,
            200,
            i -> as("/api/customers?keyword=" + enc("가상고객 " + (100 + i)), agentMid)));
    list.add(new Api("mid.home", L, 200, i -> as("/api/home", ownerMid)));
    list.add(
        new Api("mid.customer.role-owner", L, 200, i -> as("/api/customers?role=OWNER", agentMid)));
    list.add(new Api("mid.settlement.list", A, 200, i -> as("/api/settlements", ownerMid)));
    list.add(
        new Api("mid.settlement.current", A, 200, i -> as("/api/settlements/" + now, ownerMid)));
    list.add(
        new Api(
            "mid.settlement.prev6",
            A,
            200,
            i -> as("/api/settlements/" + now.minusMonths(6), ownerMid)));
    return list;
  }

  private static String enc(String value) {
    return value;
  }

  @Test
  @Order(2)
  void apiLatency() {
    guard(
        "apiLatency",
        () -> {
          PerfReport.section("API 응답시간");
          PerfReport.line(
              "| 시나리오 | 표본 | p50(ms) | p95(ms) | 최대(ms) | 요청당 SQL | 오류 | 기준 | 판정 |\n"
                  + "|---|---|---|---|---|---|---|---|---|");
          for (Api api : apis()) {
            guard(api.name(), () -> measure(api));
          }
        });
  }

  @Test
  @Order(2)
  void batchedSettlementMatchesIndividualAggregates() {
    Instant now = Instant.now();
    YearMonth currentMonth = SettlementPeriods.current(now);
    for (long office : List.of(fixture.largeOffice(), fixture.midOffice())) {
      for (int offset : List.of(0, 1, 6)) {
        var window = SettlementPeriods.window(office, currentMonth.minusMonths(offset), now);
        settlementMetrics
            .aggregateContracts(window)
            .forEach(
                (metric, total) ->
                    org.junit.jupiter.api.Assertions.assertEquals(
                        settlementMetrics.aggregate(metric, window),
                        total.longValue(),
                        metric.name()));
      }
    }
  }

  private void measure(Api api) throws Exception {
    for (int i = 0; i < 2; i++) {
      mockMvc.perform(api.request().apply(-1 - i)).andReturn();
    }
    SqlRecorder.Scenario scenario = SqlRecorder.begin(api.name());
    long tempBefore = settledTempBytes();
    List<Double> samples = new ArrayList<>();
    int errors = 0;
    long budgetEnd = System.nanoTime() + BUDGET_SECONDS * 1_000_000_000L;
    for (int i = 0; i < ITERATIONS; i++) {
      long start = System.nanoTime();
      MvcResult result = mockMvc.perform(api.request().apply(i)).andReturn();
      samples.add((System.nanoTime() - start) / 1_000_000.0);
      if (result.getResponse().getStatus() != api.expectedStatus()) {
        errors++;
        if (errors == 1) {
          PerfReport.line(
              "\n> `"
                  + api.name()
                  + "` 응답 상태 "
                  + result.getResponse().getStatus()
                  + ": "
                  + abbreviate(result.getResponse().getContentAsString())
                  + "\n");
        }
      }
      if (i >= 2 && System.nanoTime() > budgetEnd) {
        break;
      }
    }
    SqlRecorder.end();
    long tempPerRequest = (settledTempBytes() - tempBefore) / Math.max(1, samples.size());
    if (tempPerRequest > 0) {
      PerfReport.line("> `" + api.name() + "` 요청당 임시 파일 기록 " + tempPerRequest + "바이트");
    }
    Collections.sort(samples);
    double p50 = percentile(samples, 0.50);
    double p95 = percentile(samples, 0.95);
    double p99 = percentile(samples, 0.99);
    double limit = p95Limit(api);
    String verdict = errors > 0 ? "오류" : p95 <= limit && p99 <= 1000 ? "통과" : "초과";
    if (errors > 0 || p95 > limit || p99 > 1000) {
      failures++;
    }
    double sqlPerRequest = (double) scenario.statementCount() / samples.size();
    PerfReport.line(
        String.format(
            "| %s | %d | %.1f | %.1f | %.1f | %.1f | %d | %.0f | %s |",
            api.name(),
            samples.size(),
            p50,
            p95,
            samples.get(samples.size() - 1),
            sqlPerRequest,
            errors,
            limit,
            verdict));
    PerfReport.csv(
        String.format(
            "%s,%d,%.1f,%.1f,%.1f,%.1f,%d",
            api.name(),
            samples.size(),
            p50,
            p95,
            samples.get(samples.size() - 1),
            sqlPerRequest,
            errors));
    explainTop(scenario, samples.size());
  }

  private static double p95Limit(Api api) {
    if (api.category().equals("AGGREGATE")) {
      return AGGREGATE_P95_LIMIT_MS;
    }
    return requestLimit(api.request().apply(0));
  }

  private static double requestLimit(MockHttpServletRequestBuilder request) {
    var built = request.buildRequest(new org.springframework.mock.web.MockServletContext());
    String path = built.getRequestURI();
    boolean list =
        "GET".equals(built.getMethod())
            && !path.contains("/slice")
            && !path.contains("/search")
            && !path.contains("/count")
            && !path.contains("/duplicate-check")
            && !path.contains("/conflicts")
            && LIST_PARAMS.containsAll(built.getParameterMap().keySet());
    return list ? LIST_P95_LIMIT_MS : SEARCH_P95_LIMIT_MS;
  }

  private void measureFirst(String name, MockHttpServletRequestBuilder request) throws Exception {
    long start = System.nanoTime();
    MvcResult result = mockMvc.perform(request).andReturn();
    double elapsed = (System.nanoTime() - start) / 1_000_000.0;
    int errors = result.getResponse().getStatus() == 200 ? 0 : 1;
    double limit = requestLimit(request);
    if (errors > 0 || elapsed > limit) {
      failures++;
    }
    PerfReport.line(
        String.format(
            "| %s | 1 | %.1f | 첫 요청, 오류 %d, 기준 %.0f, %s |",
            name, elapsed, errors, limit, errors == 0 && elapsed <= limit ? "통과" : "미달"));
    PerfReport.csv(
        String.format("%s,1,%.1f,%.1f,%.1f,0.0,%d", name, elapsed, elapsed, elapsed, errors));
  }

  private void measureVisitWrites() {
    List<Long> coordinations =
        jdbc.queryForList(
            "SELECT id FROM visit_coordination WHERE office_id = ? AND status = 'CONFIRMED'"
                + " ORDER BY id LIMIT ?",
            Long.class,
            fixture.largeOffice(),
            ITERATIONS);
    List<Long> items =
        jdbc.queryForList(
            "SELECT si.id FROM visit_schedule_item si WHERE si.office_id = ? AND si.result ="
                + " 'SCHEDULED' ORDER BY si.id LIMIT ?",
            Long.class,
            fixture.largeOffice(),
            ITERATIONS);
    measureRolledBackWrite(
        "mixed.large.visit.coordination-update-sql",
        coordinations,
        "UPDATE visit_coordination SET manager_membership_id = CASE WHEN manager_membership_id"
            + " = ? THEN ? ELSE ? END, updated_at = now(), version = version + 1 WHERE id = ?",
        id ->
            new Object[] {
              fixture.largeFirstMember(),
              fixture.largeFirstMember() + 1,
              fixture.largeFirstMember(),
              id
            });
    measureRolledBackWrite(
        "mixed.large.visit.schedule-item-update-sql",
        items,
        "UPDATE visit_schedule_item SET scheduled_start_at = scheduled_start_at + interval '1"
            + " minute', scheduled_end_at = scheduled_end_at + interval '1 minute' WHERE id = ?",
        id -> new Object[] {id});
  }

  private void measureRolledBackWrite(
      String name, List<Long> ids, String sql, java.util.function.Function<Long, Object[]> args) {
    if (ids.isEmpty()) {
      failures++;
      PerfReport.line("> `" + name + "` 대상 행 없음");
      return;
    }
    List<Double> samples = new ArrayList<>();
    long[] wal = new long[1];
    int[] errors = new int[1];
    jdbc.execute(
        (org.springframework.jdbc.core.ConnectionCallback<Void>)
            connection -> {
              boolean autoCommit = connection.getAutoCommit();
              connection.setAutoCommit(false);
              try (var update = connection.prepareStatement(sql);
                  var lsn =
                      connection.prepareStatement("SELECT pg_current_wal_insert_lsn()::text");
                  var diff =
                      connection.prepareStatement(
                          "SELECT pg_wal_lsn_diff(pg_current_wal_insert_lsn(), ?::pg_lsn)::bigint")) {
                for (Long id : ids) {
                  String before;
                  try (var rs = lsn.executeQuery()) {
                    rs.next();
                    before = rs.getString(1);
                  }
                  Object[] values = args.apply(id);
                  for (int k = 0; k < values.length; k++) {
                    update.setObject(k + 1, values[k]);
                  }
                  long start = System.nanoTime();
                  try {
                    update.executeUpdate();
                  } catch (java.sql.SQLException e) {
                    errors[0]++;
                    connection.rollback();
                    continue;
                  }
                  samples.add((System.nanoTime() - start) / 1_000_000.0);
                  diff.setString(1, before);
                  try (var rs = diff.executeQuery()) {
                    rs.next();
                    wal[0] += rs.getLong(1);
                  }
                  connection.rollback();
                }
              } finally {
                connection.setAutoCommit(autoCommit);
              }
              return null;
            });
    if (errors[0] > 0) {
      failures++;
    }
    if (samples.isEmpty()) {
      PerfReport.line("> `" + name + "` 모든 갱신 실패 " + errors[0] + "건");
      PerfReport.csv(String.format("%s,0,NaN,NaN,NaN,0,%d", name, errors[0]));
      return;
    }
    Collections.sort(samples);
    double p50 = percentile(samples, 0.50);
    double p95 = percentile(samples, 0.95);
    PerfReport.line(
        String.format(
            "| %s | %d | %.2f | %.2f | %.2f | 행당 WAL %d바이트 | 롤백, 실패 %d |",
            name,
            samples.size(),
            p50,
            p95,
            samples.get(samples.size() - 1),
            wal[0] / samples.size(),
            errors[0]));
    PerfReport.csv(
        String.format(
            "%s,%d,%.2f,%.2f,%.2f,%d,%d",
            name,
            samples.size(),
            p50,
            p95,
            samples.get(samples.size() - 1),
            wal[0] / samples.size(),
            errors[0]));
  }

  private static String abbreviate(String text) {
    String value = text == null ? "" : text.replaceAll("\\s+", " ");
    return value.length() > 300 ? value.substring(0, 300) : value;
  }

  private static double percentile(List<Double> sorted, double fraction) {
    int index = (int) Math.ceil(fraction * sorted.size()) - 1;
    return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
  }

  private void explainTop(SqlRecorder.Scenario scenario, int requests) {
    int rank = 0;
    boolean probe = scenario.name.startsWith("mixed.large.");
    for (SqlRecorder.Stat stat : scenario.byTotalTime()) {
      if (rank >= (probe ? 8 : 3)) {
        break;
      }
      double perRequest = stat.totalMillis() / Math.max(1, requests);
      if (perRequest < (probe ? 0.5 : 8) || !SqlRecorder.explainable(stat.sql)) {
        continue;
      }
      rank++;
      List<String> plan = SqlRecorder.explain(dataSource, stat);
      String file = scenario.name + "-" + rank + ".txt";
      PerfReport.plan(
          file,
          "-- 요청당 평균 "
              + String.format("%.1f", perRequest)
              + "ms, 호출 "
              + stat.count
              + "회\n"
              + stat.sql
              + "\n\n"
              + String.join("\n", plan));
      PerfReport.line(
          String.format(
              "> `%s` SQL %d: 요청당 %.1fms, 실행계획 실행 %sms, 순차 스캔 %s (plans/%s)",
              scenario.name,
              rank,
              perRequest,
              PerfReport.executionMillis(plan),
              PerfReport.seqScans(plan),
              file));
    }
  }

  @Test
  @Order(3)
  void concurrentMix() {
    guard(
        "concurrentMix",
        () -> {
          PerfReport.section("여러 사무소 동시 요청");
          List<Cookie> cookies = new ArrayList<>();
          List<Long> offices =
              jdbc.queryForList(
                  "SELECT office_id FROM perf_seed_office ORDER BY office_id LIMIT 8", Long.class);
          SessionTestSupport sessions = new SessionTestSupport(sessionRepository);
          for (Long office : offices) {
            long first =
                jdbc.queryForObject(
                    "SELECT first_member_id FROM perf_seed_office WHERE office_id = ?",
                    Long.class,
                    office);
            long user =
                jdbc.queryForObject(
                    "SELECT user_id FROM office_membership WHERE id = ?", Long.class, first);
            cookies.add(cookie(sessions, user, first, office, StaffRole.OWNER));
          }
          List<String> urls =
              List.of(
                  "/api/properties",
                  "/api/customers",
                  "/api/home",
                  "/api/properties?keyword=" + enc("가상매물 1"),
                  "/api/customers?keyword=" + enc("가상고객 12"));
          int perThread = Math.max(10, ITERATIONS);
          ExecutorService pool = Executors.newFixedThreadPool(cookies.size());
          List<Future<List<double[]>>> futures = new ArrayList<>();
          long wall = System.nanoTime();
          for (Cookie cookie : cookies) {
            futures.add(
                pool.submit(
                    () -> {
                      List<double[]> own = new ArrayList<>();
                      for (int i = 0; i < perThread; i++) {
                        long start = System.nanoTime();
                        MvcResult result =
                            mockMvc.perform(as(urls.get(i % urls.size()), cookie)).andReturn();
                        double millis =
                            result.getResponse().getStatus() != 200
                                ? -1.0
                                : (System.nanoTime() - start) / 1_000_000.0;
                        own.add(new double[] {i % urls.size(), millis});
                      }
                      return own;
                    }));
          }
          List<Double> all = new ArrayList<>();
          List<List<Double>> byUrl = new ArrayList<>();
          for (int u = 0; u < urls.size(); u++) {
            byUrl.add(new ArrayList<>());
          }
          int errors = 0;
          for (Future<List<double[]>> future : futures) {
            for (double[] value : future.get()) {
              if (value[1] < 0) {
                errors++;
              } else {
                all.add(value[1]);
                byUrl.get((int) value[0]).add(value[1]);
              }
            }
          }
          pool.shutdown();
          Collections.sort(all);
          PerfReport.line(
              String.format(
                  "- 사무소 %d개가 각 %d회 혼합 요청, 전체 %.1f초, p50 %.1fms, p95 %.1fms, 최대 %.1fms, 오류 %d",
                  cookies.size(),
                  perThread,
                  (System.nanoTime() - wall) / 1e9,
                  percentile(all, 0.5),
                  percentile(all, 0.95),
                  all.get(all.size() - 1),
                  errors));
          if (errors > 0) {
            failures++;
            PerfReport.line("> 동시 요청 오류 " + errors + "건으로 실패");
          }
          for (int u = 0; u < urls.size(); u++) {
            List<Double> own = byUrl.get(u);
            Collections.sort(own);
            double limit = urls.get(u).contains("keyword=") ? SEARCH_P95_LIMIT_MS : 300;
            double p95 = own.isEmpty() ? Double.NaN : percentile(own, 0.95);
            double p99 = own.isEmpty() ? Double.NaN : percentile(own, 0.99);
            boolean passed = !own.isEmpty() && p95 <= limit && p99 <= 1000;
            PerfReport.line(
                String.format(
                    "- `%s` 동시 %d건, p95 %.1fms(기준 %.0f), p99 %.1fms(기준 1000)%s",
                    urls.get(u), own.size(), p95, limit, p99, passed ? "" : " 실패"));
            if (!passed) {
              failures++;
            }
          }
        });
  }

  private record MixedSample(
      String kind,
      String segment,
      int status,
      long startedNanos,
      double milliseconds,
      String route,
      String failure,
      String traceId) {}

  private static final String HOME_FE_PATH = "/api/home?todayVisitLimit=20";

  private static final String NOTIFICATION_COUNT_PATH =
      "/api/notifications?unreadOnly=true&page=0&size=25";

  private static String todayCalendarPath() {
    return "/api/home/calendar?date=" + java.time.LocalDate.now(ZoneId.of("Asia/Seoul"));
  }

  private static String homeFePath(int n) {
    return switch (n % 3) {
      case 0 -> HOME_FE_PATH;
      case 1 -> todayCalendarPath() + "&visitLimit=20";
      default -> NOTIFICATION_COUNT_PATH;
    };
  }

  private record MixedResult(int status, String traceId) {}

  private record MixedImportTiming(
      long startedNanos, long finishedNanos, Map<String, long[]> stages) {}

  private record MixedCsv(List<List<Object>> rows, byte[] file, int dataRows) {}

  private MixedCsv prepareCustomerCsv(String prefix, int offset, int rows) {
    var input = customerRows(prefix, offset, rows);
    return new MixedCsv(input, csv(input), rows);
  }

  private static final class ImportRequestWindow {
    private final java.util.concurrent.CompletableFuture<Void> started =
        new java.util.concurrent.CompletableFuture<>();
    private final java.util.concurrent.CompletableFuture<Void> finished =
        new java.util.concurrent.CompletableFuture<>();
    private final List<ThrowingRunnable> validations = new ArrayList<>();
    private int remaining;
    private long startedNanos;
    private long finishedNanos;

    private ImportRequestWindow(int batches) {
      remaining = batches;
    }

    private void beforeUpload() {
      if (startedNanos == 0) {
        startedNanos = System.nanoTime();
        started.complete(null);
      }
    }

    private void afterExecute() {
      if (--remaining == 0) {
        finishedNanos = System.nanoTime();
        finished.complete(null);
      }
    }
  }

  @Test
  @Order(3)
  void mixedActiveUsers() {
    int users = intEnv("PERF_MIXED_USERS", 0);
    if (users == 0) {
      return;
    }
    guard(
        "mixedActiveUsers",
        () -> {
          int actions = Math.max(10, ITERATIONS);
          boolean phaseCoverage = phaseCoverageEnabled();
          boolean businessMix = Boolean.parseBoolean(env("PERF_BUSINESS_MIX", "false"));
          String g10Directory = env("PERF_G10_DIRECTORY", "");
          boolean g10 = !g10Directory.isEmpty();
          if (g10 && (!businessMix || phaseCoverage || users != 99)) {
            throw new IllegalArgumentException("혼합 브라우저 보조 시험에는 일반 HTTP 세션 99개가 필요합니다.");
          }
          int participantCount = g10 ? users + 1 : users;
          var offices =
              jdbc.queryForList(
                  "SELECT s.kind, m.office_id, m.id, m.user_id, m.role FROM perf_seed_office s JOIN"
                      + " office_membership m ON m.id = s.first_member_id ORDER BY s.office_id");
          var large =
              offices.stream().filter(m -> "LARGE".equals(m.get("kind"))).findFirst().orElseThrow();
          var other = offices.stream().filter(m -> "MID".equals(m.get("kind"))).toList();
          var businessMembers =
              businessMix
                  ? jdbc.queryForList(
                      """
                      SELECT * FROM (
                        SELECT s.kind, m.office_id, m.id, m.user_id, m.role
                        FROM perf_seed_office s JOIN office_membership m ON m.office_id=s.office_id
                        WHERE m.status='APPROVED' AND m.role IN ('OWNER','AGENT')
                        ORDER BY CASE WHEN ? THEN row_number() OVER (PARTITION BY m.office_id ORDER BY m.id)
                                      ELSE 0 END, m.id
                        LIMIT ?
                      ) selected ORDER BY id
                      """,
                      phaseCoverage,
                      participantCount)
                  : List.<Map<String, Object>>of();
          if (businessMix
              && (businessMembers.stream().map(row -> row.get("user_id")).distinct().count()
                      != participantCount
                  || businessMembers.stream().map(row -> row.get("office_id")).distinct().count()
                      < 3)) {
            throw new IllegalArgumentException("서로 다른 회원과 최소 세 사무소의 성능 시험 데이터가 필요합니다.");
          }
          MixedBrowserTrial browser = g10 ? new MixedBrowserTrial(g10Directory) : null;
          Map<String, Object> browserActor = null;
          if (browser != null) {
            browserActor =
                businessMembers.reversed().stream()
                    .filter(
                        row -> "LARGE".equals(row.get("kind")) && "AGENT".equals(row.get("role")))
                    .findFirst()
                    .orElseThrow();
            businessMembers = new ArrayList<>(businessMembers);
            businessMembers.remove(browserActor);
          }
          SessionTestSupport sessions = new SessionTestSupport(sessionRepository);
          List<Cookie> cookies = new ArrayList<>();
          List<Map<String, Object>> actors = new ArrayList<>();
          long[] updateCustomers = new long[users];
          long[] updateVersions = new long[users];
          for (int i = 0; i < users; i++) {
            var office =
                businessMix
                    ? businessMembers.get(i)
                    : i % 5 == 0 ? large : other.get(i % other.size());
            long memberId = ((Number) office.get("id")).longValue();
            long officeId = ((Number) office.get("office_id")).longValue();
            actors.add(office);
            cookies.add(
                cookie(
                    sessions,
                    ((Number) office.get("user_id")).longValue(),
                    memberId,
                    officeId,
                    StaffRole.valueOf(office.get("role").toString())));
            if (businessMix) {
              updateCustomers[i] =
                  jdbc.queryForObject(
                      """
                      INSERT INTO customer (office_id, name, managing_membership_id, data_source,
                          data_purpose, processing_basis, retention_until)
                      VALUES (?, '수정 시험 고객', ?, '합성 계측', '성능 시험', 'CONSENT', current_date + 365)
                      RETURNING id
                      """,
                      Long.class,
                      officeId,
                      memberId);
              updateVersions[i] = 1;
            }
          }

          PerfReport.section("활성 사용자 혼합 부하");
          PerfReport.line(
              "- 독립 세션 "
                  + users
                  + "개, 고유 계정 "
                  + actors.stream().map(row -> row.get("user_id")).distinct().count()
                  + "개, 사무소 "
                  + actors.stream().map(row -> row.get("office_id")).distinct().count()
                  + "곳, 세션당 "
                  + actions
                  + "회, 동작 후 대기 2.2~3.8초. "
                  + (businessMix
                      ? "목록·검색·홈·계약·방문 조회·고객 등록 및 수정."
                      : "목록 50%, 검색 30%, 홈 10%, 고객 등록 10%."));
          boolean realHttp = Boolean.parseBoolean(env("PERF_MIXED_HTTP", "false"));
          if (browser != null && !realHttp) {
            throw new IllegalStateException("혼합 브라우저 시험의 업무 부하에는 실제 HTTP가 필요합니다.");
          }
          PerfReport.line(
              realHttp
                  ? "- 로컬 HTTP 소켓·서블릿 컨테이너·격리 PostgreSQL·Redis 측정. 브라우저와 외부 네트워크 지연은 별도."
                  : "- Spring MockMvc·격리 PostgreSQL·Redis 측정. 브라우저와 실제 네트워크 지연은 별도.");
          boolean withImport = Boolean.parseBoolean(env("PERF_MIXED_IMPORT", "false"));
          int previewOffices = withImport ? intEnv("PERF_MIXED_PREVIEW_OFFICES", 0) : 0;
          if (previewOffices > other.size()) {
            throw new IllegalArgumentException("동시 미리보기 사무소 수가 중형 사무소 수보다 많습니다.");
          }
          for (int k = 0; k < previewOffices; k++) {
            verifyPreviewFixture(((Number) other.get(k).get("office_id")).longValue());
          }
          var dbBefore = databaseLoad();
          var os =
              ManagementFactory.getPlatformMXBean(com.sun.management.OperatingSystemMXBean.class);
          long cpuBefore = os.getProcessCpuTime();
          var source = dataSource.unwrap(HikariDataSource.class);
          int maxPoolSize = source.getMaximumPoolSize();
          int minIdle = source.getMinimumIdle();
          if (maxPoolSize != intEnv("PERF_HIKARI_MAX_POOL_SIZE", 12)
              || minIdle != intEnv("PERF_HIKARI_MIN_IDLE", maxPoolSize)) {
            throw new IllegalStateException("지정한 회원 DB 연결 풀 크기가 적용되지 않았습니다.");
          }
          PerfReport.line("- 회원 DB 연결 풀 최대 " + maxPoolSize + ", 최소 유휴 " + minIdle);
          var pool = source.getHikariPoolMXBean();
          var pendingPeak = new AtomicInteger();
          var activePeak = new AtomicInteger();
          var sampler = Executors.newSingleThreadScheduledExecutor();
          sampler.scheduleAtFixedRate(
              () -> {
                pendingPeak.accumulateAndGet(pool.getThreadsAwaitingConnection(), Math::max);
                activePeak.accumulateAndGet(pool.getActiveConnections(), Math::max);
              },
              0,
              250,
              TimeUnit.MILLISECONDS);
          if ("true".equals(env("PERF_COLD_EDGE_ONLY", "false"))) {
            try {
              recordColdBusinessRequests(actors, cookies, updateCustomers, updateVersions);
            } finally {
              sampler.shutdownNow();
            }
            return;
          }
          int postImportActions = intEnv("PERF_MIXED_POST_IMPORT_ACTIONS", 0);
          int totalActions = actions + postImportActions;
          if (postImportActions > 0 && !withImport) {
            throw new IllegalArgumentException(
                "Trailing mixed requests require the CSV import trial.");
          }
          if (postImportActions > 0) {
            PerfReport.line("- 반입 완료 뒤 같은 세션당 혼합 요청 " + postImportActions + "회 추가.");
          }
          List<Cookie> burstCookies = new ArrayList<>();
          for (int k = 0; k < previewOffices; k++) {
            var office = other.get(k);
            burstCookies.add(
                cookie(
                    sessions,
                    ((Number) office.get("user_id")).longValue(),
                    ((Number) office.get("id")).longValue(),
                    ((Number) office.get("office_id")).longValue(),
                    StaffRole.valueOf(office.get("role").toString())));
          }
          if (phaseCoverage && (!withImport || !businessMix || !realHttp)) {
            throw new IllegalArgumentException("구간 표본 보강에는 실제 혼합 HTTP와 자료 반입이 필요합니다.");
          }
          List<CoverageTrack> coverage = phaseCoverage ? coverageTracks(actors) : List.of();
          if (phaseCoverage) {
            writePhaseCoveragePlan(coverage);
          }
          Set<String> outstandingWrites = java.util.concurrent.ConcurrentHashMap.newKeySet();
          if (phaseCoverage) {
            for (String scope : List.of("일반", "중형", "대형")) {
              outstandingWrites.add(scope + " 등록");
              outstandingWrites.add(scope + " 수정");
            }
          }
          var beforeCoverage =
              new java.util.concurrent.CountDownLatch(coverage.size() + outstandingWrites.size());
          boolean verifyLegacyKeywords = withImport && businessMix && realHttp;
          var beforeLegacy = new java.util.concurrent.CountDownLatch(verifyLegacyKeywords ? 1 : 0);
          int firstRows = Math.min(IMPORT_ROWS, SpreadsheetParser.MAX_ROWS);
          var primaryCsv = withImport ? prepareCustomerCsv("MIXED-IMP-", 0, firstRows) : null;
          List<MixedCsv> burstFiles = new ArrayList<>();
          for (int slot = 0; slot < previewOffices; slot++) {
            burstFiles.add(prepareCustomerCsv("BURST-" + slot + "-", 0, firstRows));
          }
          int importBatches = Math.ceilDiv(IMPORT_ROWS, SpreadsheetParser.MAX_ROWS);
          long importWaitSeconds =
              importBatches
                  * (IMPORT_EXPORT_LIMIT_SECONDS
                      + 3 * HTTP_TIMEOUT.toSeconds()
                      + 2 * previewObservationTimeout().toSeconds());
          if (baselinePreviewCapture()) {
            PerfReport.line("- 기준군 미리보기의 응답 관찰 상한은 90초입니다. 서비스 판정은 기존 15초 기준을 적용합니다.");
          }
          var importRequests = new ImportRequestWindow(importBatches);
          Map<String, long[]> importStages =
              Collections.synchronizedMap(new java.util.LinkedHashMap<>());
          if (browser != null) {
            browser.prepare(jdbc, browserActor, httpPort, intEnv("PERF_LARGE_CUSTOMERS", 100_000));
          }
          prepareColdDatabase();
          long beganEpochMillis = System.currentTimeMillis();
          long began = System.nanoTime();
          mixedBegan = began;
          long requestNanos;
          List<MixedSample> samples = new ArrayList<>();
          List<List<MixedSample>> userSamples = new ArrayList<>(users);
          var g10FirstRequests = new java.util.concurrent.CountDownLatch(g10 ? users : 0);
          List<MixedSample> sweepSamples = Collections.synchronizedList(new ArrayList<>());
          List<List<MixedSample>> phaseCoverageSamples = new ArrayList<>();
          List<List<MixedSample>> coverageSamples = new ArrayList<>(coverage.size());
          List<LegacyKeywordSample> legacyKeywords = List.of();
          MixedImportTiming importTiming = null;
          PREVIEW_ATTEMPTS.clear();
          IMPORT_STEPS.clear();
          IMPORT_COMPLETION_POLLS.clear();
          IMPORT_VERIFICATIONS.clear();
          boolean async = importJobExecutor instanceof AsyncImportJobExecutor;
          if ("async".equals(env("PERF_IMPORT_EXECUTOR", "sync")) && !async) {
            throw new IllegalStateException("운영 비동기 자료 이전 작업자가 적용되지 않았습니다.");
          }
          PerfReport.line("- 자료 이전 작업자 " + importJobExecutor.getClass().getSimpleName());
          ExecutorService workers =
              Executors.newFixedThreadPool(
                  users
                      + (withImport ? 2 : 0)
                      + previewOffices
                      + coverage.size()
                      + (verifyLegacyKeywords ? 1 : 0));
          var dbTiming = SqlRecorder.beginMixedTiming();
          try (dbTiming;
              var failures = new MixedFailureRecorder()) {
            Future<MixedImportTiming> importResult =
                withImport
                    ? workers.submit(
                        () -> {
                          Thread.currentThread().setName("perf-import");
                          int initialDelay = intEnv("PERF_IMPORT_DELAY_MS", 3000);
                          Thread.sleep(
                              phaseCoverage ? Math.max(25_000, initialDelay) : initialDelay);
                          if (!beforeCoverage.await(90, TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                "반입 전 순회 또는 일반 업무 쓰기 표본이 부족합니다. " + outstandingWrites);
                          }
                          if (!beforeLegacy.await(30, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("반입 전 구 고객 검색 HTTP 응답이 없습니다.");
                          }
                          pgStatStatementsDump("pre-import");
                          PerfReport.line("- CSV 동시 작업 UTC 시작 " + Instant.now());
                          runMixedCustomerImports(
                              ownerLarge, importStages, primaryCsv, importRequests);
                          PerfReport.line("- CSV 동시 작업 UTC 종료 " + Instant.now());
                          return new MixedImportTiming(
                              importRequests.startedNanos,
                              importRequests.finishedNanos,
                              importStages);
                        })
                    : null;
            Future<List<LegacyKeywordSample>> legacyResult =
                verifyLegacyKeywords
                    ? workers.submit(
                        () -> probeLegacyKeywords(ownerLarge, importRequests, beforeLegacy))
                    : null;
            List<Future<?>> previewBurst = new ArrayList<>();
            for (int k = 0; k < previewOffices; k++) {
              var office = other.get(k);
              Cookie burstCookie = burstCookies.get(k);
              int slot = k;
              previewBurst.add(
                  workers.submit(
                      () -> {
                        Thread.currentThread().setName("perf-preview-" + slot);
                        if (phaseCoverage) {
                          importRequests.started.get(100, TimeUnit.SECONDS);
                          Thread.sleep(slot * 150L);
                        } else {
                          Thread.sleep(intEnv("PERF_IMPORT_DELAY_MS", 3000) + slot * 150L);
                        }
                        runPreviewOnly(
                            burstCookie,
                            ((Number) office.get("office_id")).longValue(),
                            slot,
                            began,
                            burstFiles.get(slot));
                        return null;
                      }));
            }
            Future<?> sweep = null;
            int sweepUser = -1;
            for (int i = 0; i < users && importResult != null && coverage.isEmpty(); i++) {
              if ("LARGE".equals(actors.get(i).get("kind"))) {
                sweepUser = i;
                break;
              }
            }
            if (sweepUser >= 0) {
              int sweeper = sweepUser;
              long sweepMember = ((Number) actors.get(sweeper).get("id")).longValue();
              boolean sweepBusiness = updateCustomers[sweeper] != 0;
              List<Integer> sweepOrder = new ArrayList<>();
              var sweepRoutes = new java.util.HashSet<String>();
              for (int n = 0; n < 5_000; n++) {
                var plan = mixedPlan(sweeper, n, "대형", sweepBusiness);
                if (!plan.kind().equals("등록")
                    && !plan.kind().equals("수정")
                    && sweepRoutes.add(plan.kind() + " " + plan.route())) {
                  sweepOrder.add(n);
                }
              }
              PerfReport.line(
                  "- 대형 사무소 경로 순회: 읽기 경로 "
                      + sweepOrder.size()
                      + "개를 한 번에 하나씩, 100ms 간격으로 반입 종료까지 반복하고 종료 뒤 한 바퀴 더 돈다."
                      + " 순회 표본은 사용자 표본과 섞지 않고 구간·경로별로 따로 판정한다.");
              sweep =
                  workers.submit(
                      () -> {
                        Thread.currentThread().setName("perf-sweep");
                        Thread.sleep(intEnv("PERF_IMPORT_DELAY_MS", 3000));
                        boolean afterCycle = false;
                        while (!afterCycle) {
                          afterCycle = importResult.isDone();
                          for (int n : sweepOrder) {
                            if (!afterCycle && importResult.isDone()) {
                              break;
                            }
                            sweepSamples.add(
                                mixedRequest(
                                    cookies.get(sweeper),
                                    sweepMember,
                                    sweeper,
                                    n,
                                    "대형",
                                    realHttp,
                                    failures,
                                    updateCustomers[sweeper],
                                    updateVersions[sweeper]));
                            Thread.sleep(100L);
                          }
                        }
                        return null;
                      });
            }
            List<Future<List<MixedSample>>> futures = new ArrayList<>();
            for (int i = 0; i < users; i++) {
              int user = i;
              var office = actors.get(i);
              long memberId = ((Number) office.get("id")).longValue();
              List<MixedSample> own = Collections.synchronizedList(new ArrayList<>());
              userSamples.add(own);
              futures.add(
                  workers.submit(
                      () -> {
                        Thread.sleep(user * 30L);
                        for (int n = 0; n < totalActions; n++) {
                          if (n == actions && importResult != null) {
                            importResult.get(importWaitSeconds, TimeUnit.SECONDS);
                            Thread.sleep(user * 30L);
                          }
                          MixedSample sample =
                              mixedRequest(
                                  cookies.get(user),
                                  memberId,
                                  user,
                                  n,
                                  mixedOfficeScope(office),
                                  realHttp,
                                  failures,
                                  updateCustomers[user],
                                  updateVersions[user]);
                          own.add(sample);
                          if (g10 && n == 0) {
                            g10FirstRequests.countDown();
                          }
                          if (phaseCoverage
                              && outstandingWrites.remove(
                                  mixedOfficeScope(office) + " " + sample.kind())) {
                            beforeCoverage.countDown();
                          }
                          if (sample.kind().equals("수정") && mixedSucceeded(sample)) {
                            updateVersions[user]++;
                          }
                          if (n + 1 < totalActions) {
                            Thread.sleep(2200L + (user * 97L + n * 193L) % 1600L);
                          }
                        }
                        return own;
                      }));
            }
            List<Future<List<MixedSample>>> coverageResults = new ArrayList<>();
            for (CoverageTrack track : coverage) {
              int user = track.user();
              long memberId = ((Number) actors.get(user).get("id")).longValue();
              List<MixedSample> measured = Collections.synchronizedList(new ArrayList<>());
              coverageSamples.add(measured);
              coverageResults.add(
                  workers.submit(
                      () -> {
                        try {
                          runCoverageCycle(
                              track,
                              cookies.get(user),
                              memberId,
                              updateCustomers[user],
                              failures,
                              measured,
                              null);
                        } finally {
                          beforeCoverage.countDown();
                        }
                        importRequests.started.get(100, TimeUnit.SECONDS);
                        while (!importRequests.finished.isDone() && !importResult.isDone()) {
                          runCoverageCycle(
                              track,
                              cookies.get(user),
                              memberId,
                              updateCustomers[user],
                              failures,
                              measured,
                              importRequests.finished);
                        }
                        runCoverageCycle(
                            track,
                            cookies.get(user),
                            memberId,
                            updateCustomers[user],
                            failures,
                            measured,
                            null);
                        return measured;
                      }));
            }
            if (browser != null) {
              if (!g10FirstRequests.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("99개 활동 계정의 실제 첫 HTTP 표본을 확인하지 못했습니다.");
              }
              browser.started(users);
            }
            for (var future : futures) {
              samples.addAll(future.get(postImportActions == 0 ? 6 : 12, TimeUnit.MINUTES));
            }
            for (var result : coverageResults) {
              phaseCoverageSamples.add(result.get(5, TimeUnit.MINUTES));
            }
            if (sweep != null) {
              sweep.get(importWaitSeconds + TimeUnit.MINUTES.toSeconds(5), TimeUnit.SECONDS);
              PerfReport.line("- 대형 경로 순회 표본 " + sweepSamples.size() + "개. 사용자 표본과 따로 판정한다.");
            }
            requestNanos = System.nanoTime() - began;
            for (var burst : previewBurst) {
              burst.get(3, TimeUnit.MINUTES);
            }
            pgStatStatementsDump("post-import-remainder");
            if (importResult != null) {
              importTiming = importResult.get(importWaitSeconds, TimeUnit.SECONDS);
              double importSeconds =
                  (importTiming.finishedNanos() - importTiming.startedNanos()) / 1e9;
              PerfReport.line(
                  String.format(
                      "- 대형 사무소 격리 CSV %d행, %d개 반입 완료. 준비 포함 %.1f초, 혼합 HTTP 시작 %d밀리초 뒤 실행. 다른 사무소"
                          + " HTTP는 동시 측정.",
                      IMPORT_ROWS,
                      importBatches,
                      importSeconds,
                      (importTiming.startedNanos() - began) / 1_000_000));
            }
            if (legacyResult != null) {
              legacyKeywords = legacyResult.get(60, TimeUnit.SECONDS);
            }
          } catch (Exception | AssertionError failure) {
            workers.shutdownNow();
            try {
              List<MixedSample> observed =
                  userSamples.stream().flatMap(track -> List.copyOf(track).stream()).toList();
              writeMixedHttpSamples("mixed-http-timeline.csv", observed, began);
              List<MixedSample> coverageObserved =
                  coverageSamples.stream().flatMap(track -> List.copyOf(track).stream()).toList();
              writeMixedHttpSamples("mixed-coverage-partial.csv", coverageObserved, began);
              writeMixedHttpSamples("mixed-sweep-partial.csv", List.copyOf(sweepSamples), began);
              writeMixedDiagnostics(observed, dbTiming, activePeak.get(), pendingPeak.get());
              writePreviewAttempts();
              writeImportSteps("mixed");
              if (importRequests.started.isDone()) {
                Map<String, long[]> observedStages;
                synchronized (importStages) {
                  observedStages = new java.util.LinkedHashMap<>(importStages);
                }
                writeMixedImportStages(
                    "mixed-import-partial-stages.csv",
                    "observation",
                    began,
                    beganEpochMillis,
                    new MixedImportTiming(
                        importRequests.startedNanos, System.nanoTime(), observedStages));
              }
              PerfReport.line("- 혼합 작업 실패 전에 관측한 표본을 보존했습니다. 필수 구간 판정은 미달입니다.");
            } catch (RuntimeException evidenceFailure) {
              failure.addSuppressed(evidenceFailure);
            }
            throw failure;
          } finally {
            workers.shutdownNow();
            sampler.shutdownNow();
            if (browser != null) {
              browser.stopped();
              writeBrowserActorWindows(userSamples, began, beganEpochMillis);
            }
          }

          writeMixedTimeline(samples, began, beganEpochMillis, importTiming);
          writeMixedDiagnostics(samples, dbTiming, activePeak.get(), pendingPeak.get());
          if (withImport) {
            writePreviewAttempts();
            writeImportSteps("mixed");
          }
          try {
            for (ThrowingRunnable validation : importRequests.validations) {
              validation.run();
            }
          } finally {
            if (!IMPORT_VERIFICATIONS.isEmpty()) {
              PerfReport.write(
                  "mixed-import-verification.csv",
                  "batch_id,status,expected_succeeded,succeeded,failed,skipped,total_rows,"
                      + "first_write_epoch,last_write_epoch,verified_at\n"
                      + String.join("\n", IMPORT_VERIFICATIONS)
                      + "\n");
            }
          }
          if (verifyLegacyKeywords && !judgeLegacyKeywords(legacyKeywords, began, importTiming)) {
            failures++;
          }
          if (phaseCoverage
              ? !judgePhaseCoverage(coverage, phaseCoverageSamples, samples, began, importTiming)
              : !judgeSweep(sweepSamples, began, importTiming)) {
            failures++;
          }
          if (!PREVIEW_ATTEMPTS.isEmpty()) {
            long limited =
                PREVIEW_ATTEMPTS.stream().filter(line -> "429".equals(line.split(",")[2])).count();
            PerfReport.line(
                "- 동시 미리보기 사무소 "
                    + previewOffices
                    + "곳 + 대형 사무소 반입 1건. 미리보기 시도 "
                    + PREVIEW_ATTEMPTS.size()
                    + "회 중 429 "
                    + limited
                    + "회.");
          }
          if (withImport) {
            judgeImportSteps(
                "mixed", Math.ceilDiv(IMPORT_ROWS, SpreadsheetParser.MAX_ROWS), previewOffices);
          }
          if (postImportActions > 0) {
            long finished = importTiming.finishedNanos();
            long after = samples.stream().filter(item -> item.startedNanos() >= finished).count();
            if (after < (long) users * postImportActions) {
              throw new AssertionError(
                  "The full scheduled mixed workload must run after CSV completion.");
            }
          }
          if (businessMix) {
            int verified = 0;
            for (int index = 0; index < users; index++) {
              Long stored =
                  jdbc.queryForObject(
                      "SELECT version FROM customer WHERE id=?",
                      Long.class,
                      updateCustomers[index]);
              if (stored.longValue() == updateVersions[index]) {
                verified++;
              }
            }
            PerfReport.write(
                "mixed-business-account-controls.csv",
                "distinct_accounts,distinct_offices,customer_version_matches\n"
                    + users
                    + ","
                    + actors.stream().map(row -> row.get("office_id")).distinct().count()
                    + ","
                    + verified
                    + "\n");
            if (verified != users) {
              throw new AssertionError("수정 성공 응답과 저장된 고객 버전이 일치하지 않습니다.");
            }
          }
          double seconds = requestNanos / 1e9;
          long success = samples.stream().filter(ScalePerformanceTest::mixedSucceeded).count();
          var errors =
              samples.stream()
                  .filter(s -> !mixedSucceeded(s))
                  .collect(
                      java.util.stream.Collectors.groupingBy(
                          MixedSample::status,
                          java.util.TreeMap::new,
                          java.util.stream.Collectors.counting()));
          PerfReport.line(
              String.format(
                  "- 요청 %d개, 성공 %d개, %.1f초, %.2f RPS, 실패 상태별 %s",
                  samples.size(), success, seconds, samples.size() / seconds, errors));
          boolean passed =
              samples.size() == users * totalActions
                  && (samples.size() - success) < samples.size() * 0.001;
          var dbAfter = databaseLoad();
          PerfReport.line(
              String.format(
                  "- JVM CPU %.1f초, CPU 수 %d, Hikari 활성 최대 %d개 및 대기 최대 %d개(250ms 표본)",
                  (os.getProcessCpuTime() - cpuBefore) / 1e9,
                  Runtime.getRuntime().availableProcessors(),
                  activePeak.get(),
                  pendingPeak.get()));
          PerfReport.line(
              String.format(
                  "- PostgreSQL 블록 읽기 %,d, 버퍼 적중 %,d, 임시 기록 %,d바이트, 교착 %d건",
                  dbAfter.blocksRead() - dbBefore.blocksRead(),
                  dbAfter.blocksHit() - dbBefore.blocksHit(),
                  dbAfter.tempBytes() - dbBefore.tempBytes(),
                  dbAfter.deadlocks() - dbBefore.deadlocks()));
          for (String kind : MIXED_KINDS) {
            var times =
                samples.stream()
                    .filter(s -> kind.equals(s.kind()))
                    .filter(ScalePerformanceTest::mixedSucceeded)
                    .map(MixedSample::milliseconds)
                    .sorted()
                    .toList();
            if (times.isEmpty() && !mixedKindExpected(kind)) {
              continue;
            }
            double p50 = times.isEmpty() ? Double.NaN : percentile(times, 0.50);
            double p95 = times.isEmpty() ? Double.NaN : percentile(times, 0.95);
            double p99 = times.isEmpty() ? Double.NaN : percentile(times, 0.99);
            boolean within = p95 <= mixedP95Limit(kind) && p99 <= 1000;
            passed &= within;
            PerfReport.line(
                String.format(
                    "- %s %d개, p50 %.1fms, p95 %.1fms, p99 %.1fms, %s",
                    kind, times.size(), p50, p95, p99, within ? "통과" : "목표 미달"));
          }
          var searches =
              samples.stream()
                  .filter(s -> s.kind().equals("검색"))
                  .collect(
                      java.util.stream.Collectors.groupingBy(
                          MixedSample::segment,
                          java.util.TreeMap::new,
                          java.util.stream.Collectors.toList()));
          for (var search : searches.entrySet()) {
            long searchErrors = search.getValue().stream().filter(s -> !mixedSucceeded(s)).count();
            var times =
                search.getValue().stream()
                    .filter(ScalePerformanceTest::mixedSucceeded)
                    .map(MixedSample::milliseconds)
                    .sorted()
                    .toList();
            double p95 = times.isEmpty() ? Double.NaN : percentile(times, 0.95);
            double p99 = times.isEmpty() ? Double.NaN : percentile(times, 0.99);
            boolean within =
                searchErrors < search.getValue().size() * 0.001 && p95 <= 500 && p99 <= 1000;
            passed &= within;
            PerfReport.line(
                String.format(
                    "- 검색 %s %d개, 실패 %d, p50 %.1fms, p95 %.1fms, p99 %.1fms, %s",
                    search.getKey(),
                    search.getValue().size(),
                    searchErrors,
                    times.isEmpty() ? Double.NaN : percentile(times, 0.50),
                    p95,
                    p99,
                    within ? "통과" : "목표 미달"));
          }
          if (importTiming != null) {
            passed &= reportOverlapPhases(samples, importTiming);
          }
          PerfReport.section("대형 사무소 키워드별 실행 계획");
          measure(
              new Api(
                  "mixed.large.property.broad",
                  "LIST",
                  200,
                  i -> as("/api/properties", ownerLarge).param("keyword", "가상매물 1")));
          measure(
              new Api(
                  "mixed.large.property.selective",
                  "LIST",
                  200,
                  i -> as("/api/properties", ownerLarge).param("keyword", "가상매물 1-" + (9990 + i))));
          for (int variant : List.of(0, 2, 12)) {
            measure(
                new Api(
                    "mixed.large.property.k" + variant,
                    "LIST",
                    200,
                    i -> as("/api/properties", ownerLarge).param("keyword", "가상매물 " + variant)));
          }
          measure(
              new Api(
                  "mixed.large.customer.other",
                  "LIST",
                  200,
                  i ->
                      as("/api/customers", ownerLarge)
                          .param("keyword", "가상고객 12")
                          .param("role", "OTHER")));
          for (var otherCase :
              List.of(
                  List.of("first", "가상고객 12", "", "0"),
                  List.of("deep", "가상고객 12", "", "20"),
                  List.of("tail", "가상고객 12", "", "11"),
                  List.of("few", "가상고객 19999", "", "0"),
                  List.of("name", "가상고객 12", ",\"sort\":\"name,asc\"", "0"),
                  List.of("broad", "가상고객 1", "", "0"),
                  List.of("phone", "000-0001-0100", "", "0"),
                  List.of("digit1", "가상고객 7", "", "0"),
                  List.of("digits3", "123", "", "0"))) {
            measure(
                new Api(
                    "mixed.large.customer.slice.other." + otherCase.get(0),
                    "LIST",
                    200,
                    i ->
                        customerSliceRead(
                            ownerLarge,
                            "\"keyword\":\""
                                + otherCase.get(1)
                                + "\",\"role\":\"OTHER\""
                                + otherCase.get(2),
                            Integer.parseInt(otherCase.get(3)))));
          }
          measure(
              new Api(
                  "mixed.large.customer.other.no-keyword",
                  "LIST",
                  200,
                  i -> as("/api/customers", ownerLarge).param("role", "OTHER")));
          measure(
              new Api(
                  "mixed.large.customer.slice.other.no-keyword",
                  "LIST",
                  200,
                  i -> customerSliceRead(ownerLarge, "\"role\":\"OTHER\"", 0)));
          for (String scope : List.of("large", "mid")) {
            Cookie sweepOwner = scope.equals("large") ? ownerLarge : ownerMid;
            for (String role : List.of("", "OTHER")) {
              for (List<String> keywordCase :
                  List.of(
                      List.of("all", "가상고객"),
                      List.of("many", "가상고객 1"),
                      List.of("many-broad", "가상고객 12"),
                      List.of("mid", "가상고객 123"),
                      List.of("small", "가상고객 1234"),
                      List.of("few", "가상고객 19999"),
                      List.of("none", "없는고객"))) {
                String criteria =
                    "\"keyword\":\""
                        + keywordCase.get(1)
                        + "\""
                        + (role.isEmpty() ? "" : ",\"role\":\"" + role + "\"");
                String suffix = keywordCase.get(0) + (role.isEmpty() ? "" : ".other");
                measureFirst(
                    "mixed." + scope + ".customer.slice.keyword." + suffix + ".first",
                    customerSliceRead(sweepOwner, criteria, 0));
                measure(
                    new Api(
                        "mixed." + scope + ".customer.slice.keyword." + suffix,
                        "LIST",
                        200,
                        i -> customerSliceRead(sweepOwner, criteria, 0)));
                measureFirst(
                    "mixed." + scope + ".customer.count-limit.keyword." + suffix + ".first",
                    countBodyRead(sweepOwner, "/api/customers/count", criteria, 10_000));
                measure(
                    new Api(
                        "mixed." + scope + ".customer.count-limit.keyword." + suffix,
                        "LIST",
                        200,
                        i -> countBodyRead(sweepOwner, "/api/customers/count", criteria, 10_000)));
              }
            }
          }
          String homePath =
              Boolean.parseBoolean(env("PERF_PROPERTY_FE_PATHS", "false"))
                  ? HOME_FE_PATH
                  : "/api/home";
          measure(new Api("mixed.large.home", "LIST", 200, i -> as(homePath, ownerLarge)));
          measure(
              new Api(
                  "mixed.large.home.calendar-today",
                  "LIST",
                  200,
                  i -> as(homeFePath(1), ownerLarge)));
          measure(
              new Api("mixed.large.home.legacy", "LIST", 200, i -> as("/api/home", ownerLarge)));
          measure(
              new Api(
                  "mixed.large.home.calendar-today.legacy",
                  "LIST",
                  200,
                  i -> as(todayCalendarPath(), ownerLarge)));
          measure(
              new Api(
                  "mixed.large.notifications.unread",
                  "LIST",
                  200,
                  i -> as(NOTIFICATION_COUNT_PATH, ownerLarge)));
          measureVisitWrites();
          measure(
              new Api(
                  "mixed.large.visit.list",
                  "LIST",
                  200,
                  i -> as("/api/visit-coordinations", ownerLarge)));
          measure(
              new Api(
                  "mixed.large.visit.confirmed",
                  "LIST",
                  200,
                  i -> as("/api/visit-coordinations", ownerLarge).param("status", "CONFIRMED")));
          measure(
              new Api(
                  "mixed.large.contract.list", "LIST", 200, i -> as("/api/contracts", ownerLarge)));
          measure(
              new Api(
                  "mixed.large.customer.keyword",
                  "LIST",
                  200,
                  i -> as("/api/customers", ownerLarge).param("keyword", "가상고객 12")));
          for (var keywordCase :
              List.of(
                  List.of("phone", "000-0001-0100"),
                  List.of("digit1", "가상고객 7"),
                  List.of("digits3", "123"),
                  List.of("mid", "가상고객 123"),
                  List.of("small", "가상고객 1234"))) {
            measure(
                new Api(
                    "mixed.large.customer.keyword-" + keywordCase.get(0),
                    "LIST",
                    200,
                    i -> as("/api/customers", ownerLarge).param("keyword", keywordCase.get(1))));
          }
          measure(
              new Api(
                  "mixed.large.customer.broad",
                  "LIST",
                  200,
                  i -> as("/api/customers", ownerLarge).param("keyword", "가상고객 1")));
          measure(
              new Api(
                  "mixed.large.customer.list", "LIST", 200, i -> as("/api/customers", ownerLarge)));
          measure(
              new Api(
                  "mixed.large.property.list",
                  "LIST",
                  200,
                  i -> as("/api/properties", ownerLarge)));
          if (phaseCoverage) {
            passed &= verifyCoverageDensities(coverage, cookies);
          }
          if (!passed) {
            throw new AssertionError("혼합 부하 SLO 미충족");
          }
        });
  }

  private record ColdBusinessRoute(
      String scope, StaffRole role, String kind, String path, int delay) {}

  private void recordStartupWarmupResult() {
    Instant warmupObservedAt = null;
    String text;
    try {
      Class<?> type = Class.forName("com.sairo.be.global.web.StartupWarmupRunner");
      var beans = applicationContext.getBeansOfType(type);
      if (beans.isEmpty()) {
        text = "예열 러너 없음(비활성 또는 미등록)";
      } else {
        var method = type.getDeclaredMethod("lastResult");
        method.setAccessible(true);
        var runner = beans.values().iterator().next();
        long pollDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (method.invoke(runner) == null && System.nanoTime() < pollDeadline) {
          Thread.sleep(50);
        }
        if (method.invoke(runner) != null) {
          warmupObservedAt = Instant.now();
        }
        text = "lastResult=" + method.invoke(runner);
      }
    } catch (ClassNotFoundException e) {
      text = "예열 러너 클래스 없음";
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      text = "예열 결과 대기 중단";
    } catch (ReflectiveOperationException | RuntimeException e) {
      text = "예열 결과 조회 실패 " + e.getClass().getSimpleName();
    }
    PerfReport.write(
        "warmup-result.txt",
        text
            + "\nSAIRO_WARMUP_ENABLED="
            + System.getenv("SAIRO_WARMUP_ENABLED")
            + "\n예열 결과 최초 확인 시각(완료의 상한)="
            + warmupObservedAt
            + "\n측정 요청 시작 직전 시각="
            + Instant.now()
            + "\n기록 시각="
            + Instant.now()
            + "\n");
  }

  private void recordColdBusinessRequests(
      List<Map<String, Object>> actors, List<Cookie> cookies, long[] ids, long[] versions)
      throws Exception {
    recordStartupWarmupResult();
    var tracks = coverageTracks(actors);
    var routes =
        List.of(
            new ColdBusinessRoute("일반", StaffRole.AGENT, "방문", "GET /api/visit-coordinations", 607),
            new ColdBusinessRoute("일반", StaffRole.OWNER, "방문", "GET /api/visit-coordinations", 725),
            new ColdBusinessRoute(
                "대형", StaffRole.AGENT, "홈 달력", "GET /api/home/calendar?visitLimit", 1490),
            new ColdBusinessRoute(
                "대형",
                StaffRole.AGENT,
                "정확 건수",
                "POST /api/customers/count keyword-with-OTHER exact match-many",
                2036),
            new ColdBusinessRoute(
                "대형", StaffRole.OWNER, "홈", "GET /api/home?todayVisitLimit", 2546),
            new ColdBusinessRoute(
                "일반", StaffRole.AGENT, "홈 달력", "GET /api/home/calendar?visitLimit", 3000),
            new ColdBusinessRoute("중형", StaffRole.OWNER, "목록", "POST /api/customers/slice", 3300),
            new ColdBusinessRoute(
                "중형",
                StaffRole.AGENT,
                "검색",
                "POST /api/customers/slice keyword-only match-few",
                3600),
            new ColdBusinessRoute(
                "대형",
                StaffRole.OWNER,
                "검색",
                "POST /api/customers/slice keyword-with-OTHER match-many",
                3900),
            new ColdBusinessRoute(
                "대형",
                StaffRole.OWNER,
                "검색",
                "POST /api/customers/slice keyword-with-OTHER match-few",
                4200),
            new ColdBusinessRoute(
                "대형",
                StaffRole.OWNER,
                "정확 건수",
                "POST /api/customers/count keyword-only exact match-many",
                4500),
            new ColdBusinessRoute(
                "대형", StaffRole.AGENT, "검색", "POST /api/properties/slice match-none", 4800),
            new ColdBusinessRoute(
                "대형",
                StaffRole.AGENT,
                "정확 건수",
                "POST /api/properties/count exact match-few",
                5100));
    int owner =
        tracks.stream()
            .filter(track -> track.scope().equals("대형") && track.role() == StaffRole.OWNER)
            .findFirst()
            .orElseThrow()
            .user();
    prepareColdDatabase();
    long began = System.nanoTime();
    mixedBegan = began;
    var timing = SqlRecorder.beginMixedTiming();
    try (timing;
        var failures = new MixedFailureRecorder();
        var workers = Executors.newFixedThreadPool(actors.size() + routes.size() + 1)) {
      var legacy =
          workers.submit(
              () ->
                  probeLegacyKeyword(
                      as("/api/customers", cookies.get(owner))
                          .param("keyword", "가상고객 12")
                          .param("size", "25")));
      List<Future<MixedSample>> workload = new ArrayList<>();
      for (int i = 0; i < actors.size(); i++) {
        int user = i;
        workload.add(
            workers.submit(
                () ->
                    coldBusinessRequest(
                        actors, cookies, ids, versions, failures, user, 0, user * 30)));
      }
      List<Future<MixedSample>> targets = new ArrayList<>();
      for (ColdBusinessRoute route : routes) {
        var actor =
            tracks.stream()
                .filter(
                    track -> track.scope().equals(route.scope()) && track.role() == route.role())
                .findFirst()
                .orElseThrow();
        int action = actor.sequence().get(new CoveragePath(route.kind(), route.path()));
        targets.add(
            workers.submit(
                () ->
                    coldBusinessRequest(
                        actors,
                        cookies,
                        ids,
                        versions,
                        failures,
                        actor.user(),
                        action,
                        route.delay())));
      }
      var first = legacy.get(30, TimeUnit.SECONDS);
      PerfReport.write(
          "cold-legacy-http.csv",
          "route,status,start_ms,latency_ms,trace_id\n"
              + first.route()
              + ","
              + first.status()
              + ","
              + (first.start() - began) / 1_000_000.0
              + ","
              + first.milliseconds()
              + ","
              + first.traceId()
              + "\n");
      List<MixedSample> observedTargets = new ArrayList<>();
      for (var target : targets) {
        observedTargets.add(target.get(30, TimeUnit.SECONDS));
      }
      List<MixedSample> observedWorkload = new ArrayList<>();
      for (var request : workload) {
        observedWorkload.add(request.get(30, TimeUnit.SECONDS));
      }
      writeMixedHttpSamples("cold-edge-http.csv", observedTargets, began);
      writeMixedHttpSamples("cold-edge-background.csv", observedWorkload, began);
      PerfReport.write("cold-request-jdbc.csv", timing.traceCsv());
      if (first.status() != 200
          || observedTargets.stream().anyMatch(sample -> !mixedSucceeded(sample))) {
        throw new AssertionError("냉기 진단 대상 응답 실패");
      }
    }
    coldDistributionProbes(actors, cookies, owner);
  }

  private record ColdDistributionCase(String distribution, String keyword, int matches) {}

  private void coldDistributionProbes(
      List<Map<String, Object>> actors, List<Cookie> cookies, int owner) throws Exception {
    if (!"true".equals(env("PERF_COLD_DISTRIBUTION", "false"))) {
      return;
    }
    long officeId = ((Number) actors.get(owner).get("office_id")).longValue();
    long membershipId = ((Number) actors.get(owner).get("id")).longValue();
    List<ColdDistributionCase> cases = new ArrayList<>();
    String[] suffixes = {"가", "나", "다"};
    int[] sizes = {9_000, 20_000, 60_000};
    for (String distribution : List.of("최신", "균등", "과거")) {
      for (int i = 0; i < sizes.length; i++) {
        cases.add(
            new ColdDistributionCase(distribution, "분포" + distribution + suffixes[i], sizes[i]));
      }
    }
    String updatedAt =
        "CASE CAST(? AS text) WHEN '최신' THEN now() - g * interval '1 microsecond'"
            + " WHEN '과거' THEN now() - interval '900 days' - g * interval '1 second'"
            + " ELSE now() - ((g::bigint * 7919) % 730) * interval '1 day'"
            + " - ((g::bigint * 104729) % 86400) * interval '1 second' END";
    long seedStarted = System.nanoTime();
    for (var one : cases) {
      for (int from = 1; from <= one.matches(); from += 5_000) {
        int to = Math.min(one.matches(), from + 4_999);
        jdbc.update(
            "INSERT INTO customer (office_id, name, managing_membership_id, data_source,"
                + " data_purpose, retention_until, updated_at) SELECT ?, CAST(? AS text) || ' 고객 ' || g, ?,"
                + " 'PERF', 'PERF', current_date + 1825, "
                + updatedAt
                + " FROM generate_series(?, ?) g",
            officeId,
            one.keyword(),
            membershipId,
            one.distribution(),
            from,
            to);
      }
    }
    jdbc.execute("ANALYZE customer");
    PerfReport.line(
        "- 냉기 분포 시험 고객 "
            + cases.stream().mapToInt(ColdDistributionCase::matches).sum()
            + "건 적재 "
            + (System.nanoTime() - seedStarted) / 1_000_000_000L
            + "초(대형 사무소, 전화 없음, 최신·균등·과거 몰림 × 일치 9천·2만·6만).");
    var csv = new StringBuilder("case,distribution,matches,route,status,latency_ms,trace_id\n");
    var timing = SqlRecorder.beginMixedTiming();
    try (timing) {
      for (var one : cases) {
        prepareColdDatabase();
        var sample =
            probeLegacyKeyword(
                as("/api/customers", cookies.get(owner))
                    .param("keyword", one.keyword())
                    .param("size", "25"));
        csv.append(one.keyword())
            .append(',')
            .append(one.distribution())
            .append(',')
            .append(one.matches())
            .append(',')
            .append(sample.route())
            .append(',')
            .append(sample.status())
            .append(',')
            .append(sample.milliseconds())
            .append(',')
            .append(sample.traceId())
            .append('\n');
      }
      prepareColdDatabase();
      var property =
          probeLegacyKeyword(
              as("/api/properties", cookies.get(owner))
                  .param("keyword", "가상매물")
                  .param("size", "25"));
      csv.append("가상매물,전체,500000,")
          .append(property.route())
          .append(',')
          .append(property.status())
          .append(',')
          .append(property.milliseconds())
          .append(',')
          .append(property.traceId())
          .append('\n');
      PerfReport.write("cold-dist-http.csv", csv.toString());
      PerfReport.write("cold-dist-jdbc.csv", timing.traceCsv());
    }
    coldDeepProbes(cookies, owner);
  }

  private void coldDeepProbes(List<Cookie> cookies, int owner) throws Exception {
    var cookie = cookies.get(owner);
    var csv = new StringBuilder("case,route,status,latency_ms,trace_id\n");
    var requests = new java.util.LinkedHashMap<String, MockHttpServletRequestBuilder>();
    requests.put(
        "깊은 offset 가상고객 12 page=80",
        as("/api/customers", cookie)
            .param("keyword", "가상고객 12")
            .param("page", "80")
            .param("size", "25"));
    requests.put(
        "깊은 offset 가상고객 12 page=200",
        as("/api/customers", cookie)
            .param("keyword", "가상고객 12")
            .param("page", "200")
            .param("size", "25"));
    requests.put(
        "깊은 offset 균등 2만 page=200",
        as("/api/customers", cookie)
            .param("keyword", "분포균등나")
            .param("page", "200")
            .param("size", "25"));
    requests.put(
        "깊은 offset 과거 2만 page=200",
        as("/api/customers", cookie)
            .param("keyword", "분포과거나")
            .param("page", "200")
            .param("size", "25"));
    requests.put(
        "깊은 offset 최신 6만 page=1000",
        as("/api/customers", cookie)
            .param("keyword", "분포최신다")
            .param("page", "1000")
            .param("size", "25"));
    requests.put(
        "깊은 offset 가상고객 1 page=2000",
        as("/api/customers", cookie)
            .param("keyword", "가상고객 1")
            .param("page", "2000")
            .param("size", "25"));
    requests.put(
        "깊은 offset 가상고객 1 page=5000",
        as("/api/customers", cookie)
            .param("keyword", "가상고객 1")
            .param("page", "5000")
            .param("size", "25"));
    requests.put("업무 목록 size=25", as("/api/tasks", cookie).param("size", "25"));
    requests.put(
        "업무 목록 size=100 page=40",
        as("/api/tasks", cookie).param("size", "100").param("page", "40"));
    requests.put("계약 목록 기본", as("/api/contracts", cookie).param("size", "25"));
    requests.put(
        "계약 목록 주소 필터",
        as("/api/contracts", cookie).param("propertyAddress", "가상").param("size", "25"));
    requests.put(
        "계약 목록 종료 예정 필터",
        as("/api/contracts", cookie).param("leaseEndWithinDays", "90").param("size", "25"));
    for (var entry : requests.entrySet()) {
      prepareColdDatabase();
      appendColdDeepRow(csv, entry.getKey(), probeLegacyKeyword(entry.getValue()));
    }
    String[] walks = {"가상고객 12", "분포균등나", "분포과거나"};
    int[] startPages = {0, 200};
    for (String keyword : walks) {
      for (int startPage : startPages) {
        prepareColdDatabase();
        String cursor = null;
        for (int hop = 0; hop < 40; hop++) {
          var builder =
              cursor == null
                  ? customerSliceRead(cookie, "\"keyword\":\"" + keyword + "\"", startPage)
                  : post("/api/customers/slice")
                      .cookie(cookie, xsrf())
                      .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(
                          "{\"criteria\":{\"keyword\":\""
                              + keyword
                              + "\"},\"cursor\":\""
                              + cursor
                              + "\",\"size\":25}");
          HttpRequest request = httpRequest(builder, HTTP_TIMEOUT);
          long began = System.nanoTime();
          var response = importResponse(request);
          double milliseconds = (System.nanoTime() - began) / 1_000_000.0;
          appendColdDeepRow(
              csv,
              "cursor " + keyword + " 시작 page=" + startPage + " hop=" + hop,
              new LegacyKeywordSample(
                  "POST /api/customers/slice",
                  response.statusCode(),
                  began,
                  milliseconds,
                  traceId(response)));
          if (response.statusCode() != 200) {
            break;
          }
          var next = IMPORT_JSON.readTree(response.body()).path("nextCursor");
          if (next.isMissingNode() || next.isNull()) {
            break;
          }
          cursor = next.asText();
        }
      }
    }
    PerfReport.write("cold-deep-http.csv", csv.toString());
  }

  private static void appendColdDeepRow(
      StringBuilder csv, String label, LegacyKeywordSample sample) {
    csv.append(label.replace(',', ' '))
        .append(',')
        .append(sample.route())
        .append(',')
        .append(sample.status())
        .append(',')
        .append(sample.milliseconds())
        .append(',')
        .append(sample.traceId())
        .append('\n');
  }

  private MixedSample coldBusinessRequest(
      List<Map<String, Object>> actors,
      List<Cookie> cookies,
      long[] ids,
      long[] versions,
      MixedFailureRecorder failures,
      int user,
      int action,
      int delay)
      throws InterruptedException {
    Thread.sleep(delay);
    var actor = actors.get(user);
    return mixedRequest(
        cookies.get(user),
        ((Number) actor.get("id")).longValue(),
        user,
        action,
        mixedOfficeScope(actor),
        true,
        failures,
        ids[user],
        versions[user]);
  }

  private void prepareColdDatabase() throws Exception {
    String reset = env("PERF_COLD_RESET_SCRIPT", "");
    if (reset.isBlank()) {
      return;
    }
    Process process =
        new ProcessBuilder("bash", reset).redirectErrorStream(true).inheritIO().start();
    if (!process.waitFor(75, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new IllegalStateException("격리 PostgreSQL 냉기 준비 시간이 초과됐습니다.");
    }
    if (process.exitValue() != 0) {
      throw new IllegalStateException("격리 PostgreSQL 냉기·CPU 증빙 검증에 실패했습니다.");
    }
    PerfReport.line(
        "- 실제 DB 재시작·호스트 캐시 정리·CPU 재검증 및 제품 버퍼 0 확인. 앱의 기존 풀은 정상적인 연결 검증·재접속 절차를 그대로 사용.");
  }

  private long settledTempBytes() {
    if (intEnv("PERF_MIXED_USERS", 0) > 0) {
      try {
        Thread.sleep(1500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    return databaseLoad().tempBytes();
  }

  private record DatabaseLoad(long blocksRead, long blocksHit, long tempBytes, long deadlocks) {}

  private DatabaseLoad databaseLoad() {
    return jdbc.queryForObject(
        """
        SELECT blks_read, blks_hit, temp_bytes, deadlocks
          FROM pg_stat_database WHERE datname = current_database()
        """,
        (rs, row) -> new DatabaseLoad(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)));
  }

  private static boolean mixedSucceeded(MixedSample sample) {
    return sample.status() == (sample.kind().equals("등록") ? 201 : 200);
  }

  private static void writeMixedDiagnostics(
      List<MixedSample> samples, SqlRecorder.MixedTiming timing, int activePeak, int pendingPeak) {
    if ("true".equals(System.getenv("PERF_COLD_REQUEST_TRACE"))) {
      PerfReport.write("cold-request-jdbc.csv", timing.traceCsv());
    }
    var failures = new java.util.TreeMap<String, Integer>();
    for (MixedSample sample : samples) {
      if (!mixedSucceeded(sample)) {
        String classification =
            sample.failure().isEmpty() ? "UNEXPECTED_HTTP_STATUS" : sample.failure();
        failures.merge(
            sample.route() + "," + sample.status() + "," + classification, 1, Integer::sum);
      }
    }
    var rows = new StringBuilder("route,http_status,classification,count\n");
    failures.forEach(
        (classification, count) ->
            rows.append(classification).append(',').append(count).append('\n'));
    PerfReport.write("mixed-failures.csv", rows.toString());
    PerfReport.write(
        "mixed-db-timing.csv",
        "operation,calls,total_ms,max_ms\n"
            + timing.connectionAcquire.csv("jdbc_connection_acquire")
            + timing.statementExecute.csv("jdbc_statement_execute"));
    PerfReport.write(
        "mixed-pool-peaks.csv",
        "sample_interval_ms,active_peak,pending_peak\n250,"
            + activePeak
            + ","
            + pendingPeak
            + "\n");
  }

  private record CoveragePath(String kind, String route) {}

  private record CoverageTrack(
      int user, String scope, StaffRole role, Map<CoveragePath, Integer> sequence) {}

  private static boolean phaseCoverageEnabled() {
    return Boolean.parseBoolean(env("PERF_PHASE_COVERAGE", "false"));
  }

  private static String mixedOfficeScope(Map<String, Object> actor) {
    return switch (actor.get("kind").toString()) {
      case "LARGE" -> "대형";
      case "MID" -> "중형";
      case "GENERAL" -> "일반";
      default -> throw new IllegalArgumentException("알 수 없는 시험 사무소 규모: " + actor.get("kind"));
    };
  }

  private static List<CoverageTrack> coverageTracks(List<Map<String, Object>> actors) {
    List<CoverageTrack> tracks = new ArrayList<>();
    for (String scope : List.of("일반", "중형", "대형")) {
      for (StaffRole role : List.of(StaffRole.OWNER, StaffRole.AGENT)) {
        int user = -1;
        for (int i = 0; i < actors.size(); i++) {
          if (mixedOfficeScope(actors.get(i)).equals(scope)
              && actors.get(i).get("role").toString().equals(role.name())) {
            user = i;
            break;
          }
        }
        if (user < 0) {
          throw new IllegalArgumentException("반입 구간 계획에 사무소·역할 누락: " + scope + " " + role);
        }
        var sequence = new java.util.LinkedHashMap<CoveragePath, Integer>();
        // 13개 업무와 n의 일치 밀도·역할 조건이 한 주기를 이루는 시도 번호.
        for (int n = 0; n < 13 * 18; n++) {
          MixedPlan plan = mixedPlan(user, n, scope, true);
          if (!plan.kind().equals("등록") && !plan.kind().equals("수정")) {
            sequence.putIfAbsent(new CoveragePath(plan.kind(), plan.route()), n);
          }
        }
        tracks.add(new CoverageTrack(user, scope, role, sequence));
      }
    }
    return tracks;
  }

  private void runCoverageCycle(
      CoverageTrack track,
      Cookie cookie,
      long memberId,
      long existingCustomer,
      MixedFailureRecorder failures,
      List<MixedSample> measured,
      Future<?> stopped)
      throws InterruptedException {
    for (int n : track.sequence().values()) {
      if (stopped != null && stopped.isDone()) {
        break;
      }
      measured.add(
          mixedRequest(
              cookie,
              memberId,
              track.user(),
              n,
              track.scope(),
              true,
              failures,
              existingCustomer,
              0));
      Thread.sleep(100L);
    }
  }

  private static void writePhaseCoveragePlan(List<CoverageTrack> tracks) {
    var plan = new StringBuilder("phase,scope,role,kind,route,minimum\n");
    for (String phase : List.of("before", "overlap", "after")) {
      for (CoverageTrack track : tracks) {
        for (CoveragePath path : track.sequence().keySet()) {
          plan.append(
              String.join(
                  ",", phase, track.scope(), track.role().name(), path.kind(), path.route()));
          plan.append(",1\n");
        }
      }
      for (String scope : List.of("일반", "중형", "대형")) {
        plan.append(String.join(",", phase, scope, "업무 사용자", "등록", "POST /api/customers"));
        plan.append(",1\n");
        plan.append(
            String.join(",", phase, scope, "업무 사용자", "수정", "PATCH /api/customers/{customerId}"));
        plan.append(",1\n");
      }
    }
    PerfReport.write("mixed-phase-coverage-plan.csv", plan.toString());
  }

  private static boolean judgePhaseCoverage(
      List<CoverageTrack> tracks,
      List<List<MixedSample>> measured,
      List<MixedSample> users,
      long began,
      MixedImportTiming timing) {
    var details =
        new StringBuilder("phase,scope,role,kind,route,status,start_ms,latency_ms,trace_id\n");
    var verdicts =
        new StringBuilder(
            "phase,scope,role,kind,route,actual,failures,first_ms,p50_ms,p95_ms,p99_ms,pass\n");
    boolean passed = true;
    for (String phase : List.of("before", "overlap", "after")) {
      for (int i = 0; i < tracks.size(); i++) {
        CoverageTrack track = tracks.get(i);
        var groups = new java.util.HashMap<CoveragePath, List<MixedSample>>();
        for (MixedSample sample : measured.get(i)) {
          if (mixedPhase(sample, timing).equals(phase)) {
            var key = new CoveragePath(sample.kind(), sample.route());
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(sample);
            details.append(
                String.format(
                    java.util.Locale.ROOT,
                    "%s,%s,%s,%s,%s,%d,%.3f,%.3f,%s%n",
                    phase,
                    track.scope(),
                    track.role(),
                    sample.kind(),
                    sample.route(),
                    sample.status(),
                    (sample.startedNanos() - began) / 1_000_000.0,
                    sample.milliseconds(),
                    sample.traceId()));
          }
        }
        for (CoveragePath expected : track.sequence().keySet()) {
          String prefix =
              String.join(
                  ",",
                  phase,
                  track.scope(),
                  track.role().name(),
                  expected.kind(),
                  expected.route());
          passed &=
              appendCoverageVerdict(
                  verdicts, prefix, expected.kind(), groups.getOrDefault(expected, List.of()));
        }
      }
      for (String scope : List.of("일반", "중형", "대형")) {
        for (String kind : List.of("등록", "수정")) {
          String route =
              kind.equals("등록") ? "POST /api/customers" : "PATCH /api/customers/{customerId}";
          String prefix = String.join(",", phase, scope, "업무 사용자", kind, route);
          var group =
              users.stream()
                  .filter(
                      sample ->
                          sample.segment().endsWith(" " + scope) && sample.kind().equals(kind))
                  .filter(sample -> mixedPhase(sample, timing).equals(phase))
                  .toList();
          passed &= appendCoverageVerdict(verdicts, prefix, kind, group);
        }
      }
    }
    PerfReport.write("mixed-phase-coverage-http.csv", details.toString());
    PerfReport.write("mixed-phase-coverage-verdicts.csv", verdicts.toString());
    PerfReport.line("- 별도 구간·사무소·역할·개별 경로 표본 판정 " + (passed ? "통과" : "미달"));
    return passed;
  }

  private static boolean appendCoverageVerdict(
      StringBuilder out, String prefix, String kind, List<MixedSample> group) {
    var elapsed =
        group.stream()
            .filter(ScalePerformanceTest::mixedSucceeded)
            .map(MixedSample::milliseconds)
            .sorted()
            .toList();
    long bad = group.size() - elapsed.size();
    double p95 = nearestRank(elapsed, 0.95);
    double p99 = nearestRank(elapsed, 0.99);
    double first =
        group.stream()
            .min(java.util.Comparator.comparingLong(MixedSample::startedNanos))
            .map(MixedSample::milliseconds)
            .orElse(Double.NaN);
    boolean passed =
        bad == 0
            && first <= 1_000
            && p95 <= mixedP95Limit(kind)
            && p99 <= 1_000
            && elapsed.stream().allMatch(ms -> Double.isFinite(ms) && ms > 0);
    out.append(
        String.format(
            java.util.Locale.ROOT,
            "%s,%d,%d,%.3f,%.3f,%.3f,%.3f,%b%n",
            prefix,
            group.size(),
            bad,
            first,
            nearestRank(elapsed, 0.5),
            p95,
            p99,
            passed));
    return passed;
  }

  private static String mixedPhase(MixedSample sample, MixedImportTiming timing) {
    return sample.startedNanos() < timing.startedNanos()
        ? "before"
        : sample.startedNanos() <= timing.finishedNanos() ? "overlap" : "after";
  }

  private boolean verifyCoverageDensities(List<CoverageTrack> tracks, List<Cookie> cookies)
      throws Exception {
    var observed = new StringBuilder("scope,resource,role,density,keyword,status,total,capped\n");
    boolean passed = true;
    for (var track : tracks) {
      if (track.role() != StaffRole.OWNER) {
        continue;
      }
      Cookie cookie = cookies.get(track.user());
      for (String resource : List.of("customers", "properties")) {
        boolean customer = resource.equals("customers");
        for (String role : customer ? List.of("기본", "OTHER") : List.of("기본")) {
          long[] totals = new long[3];
          for (int match = 0; match < totals.length; match++) {
            String keyword =
                customer
                    ? customerMatchKeyword(track.scope(), role.equals("OTHER") ? 1 : 0, match)
                    : propertyMatchKeyword(track.scope(), match);
            String criteria =
                "\"keyword\":\""
                    + keyword
                    + "\""
                    + (role.equals("OTHER") ? ",\"role\":\"OTHER\"" : "");
            MvcResult response =
                mockMvc
                    .perform(countBodyRead(cookie, "/api/" + resource + "/count", criteria, 0))
                    .andReturn();
            int status = response.getResponse().getStatus();
            var body = AuthFlowSupport.json(response);
            totals[match] = body.path("totalElements").asLong(-1);
            boolean capped = body.path("capped").asBoolean(true);
            passed &= status == 200 && !capped && totals[match] >= 0;
            observed
                .append(
                    String.join(
                        ",",
                        track.scope(),
                        resource,
                        role,
                        MATCH_CLASS_LABELS[match],
                        keyword,
                        String.valueOf(status),
                        String.valueOf(totals[match]),
                        String.valueOf(capped)))
                .append('\n');
          }
          passed &= totals[0] > totals[1] && totals[1] > 0 && totals[2] == 0;
        }
      }
    }
    PerfReport.write("mixed-match-densities.csv", observed.toString());
    return passed;
  }

  private static boolean judgeSweep(List<MixedSample> sweep, long began, MixedImportTiming timing) {
    if (timing == null) {
      return true;
    }
    writeMixedHttpSamples("mixed-sweep-timeline.csv", sweep, began);
    PerfReport.section("대형 사무소 경로 순회 (반입 중·종료 뒤, 사용자 표본과 별도)");
    PerfReport.line(
        "| 구간 | 종류 | 대상 | 경로 | 요청 | 실패 | 첫 요청(ms) | p50(ms) | p95(ms) | p99(ms) | 판정 |\n"
            + "|---|---|---|---|---|---|---|---|---|---|---|");
    List<String> keys =
        sweep.stream()
            .map(s -> s.kind() + "\t" + s.segment() + "\t" + s.route())
            .distinct()
            .sorted()
            .toList();
    boolean passed = !keys.isEmpty();
    long overlapSamples =
        sweep.stream()
            .filter(
                s ->
                    s.startedNanos() >= timing.startedNanos()
                        && s.startedNanos() <= timing.finishedNanos())
            .count();
    String shortage =
        String.format(
            "표본 없음 미달(증거 부족: 반입 %.1f초 동안 순회 %d회, 경로 %d개)",
            (timing.finishedNanos() - timing.startedNanos()) / 1e9, overlapSamples, keys.size());
    for (String phase : List.of("overlap", "after")) {
      for (String key : keys) {
        String[] part = key.split("\t", -1);
        var group =
            sweep.stream()
                .filter(s -> (s.kind() + "\t" + s.segment() + "\t" + s.route()).equals(key))
                .filter(
                    s ->
                        phase.equals("overlap")
                            ? s.startedNanos() >= timing.startedNanos()
                                && s.startedNanos() <= timing.finishedNanos()
                            : s.startedNanos() > timing.finishedNanos())
                .toList();
        if (group.isEmpty()) {
          passed = false;
          PerfReport.line(
              String.format(
                  "| %s | %s | %s | %s | 0 | 0 | - | - | - | - | %s |",
                  phase,
                  part[0],
                  part[1],
                  part[2],
                  phase.equals("overlap") ? shortage : "표본 없음 미달"));
          continue;
        }
        long failed = group.stream().filter(s -> !mixedSucceeded(s)).count();
        var times =
            group.stream()
                .filter(ScalePerformanceTest::mixedSucceeded)
                .map(MixedSample::milliseconds)
                .sorted()
                .toList();
        double p95 = nearestRank(times, 0.95);
        double p99 = nearestRank(times, 0.99);
        var firstSample =
            group.stream().min(java.util.Comparator.comparingLong(MixedSample::startedNanos)).get();
        boolean within =
            failed < group.size() * 0.001
                && p95 <= mixedP95Limit(part[0])
                && p99 <= 1000
                && mixedSucceeded(firstSample)
                && firstSample.milliseconds() <= 1000;
        passed &= within;
        PerfReport.line(
            String.format(
                "| %s | %s | %s | %s | %d | %d | %.1f%s | %.1f | %.1f | %.1f | %s |",
                phase,
                part[0],
                part[1],
                part[2],
                group.size(),
                failed,
                firstSample.milliseconds(),
                mixedSucceeded(firstSample) ? "" : " (" + firstSample.status() + ")",
                nearestRank(times, 0.50),
                p95,
                p99,
                within ? "통과" : "미달"));
      }
    }
    return passed;
  }

  private static void writeMixedHttpSamples(String file, List<MixedSample> samples, long began) {
    var rows =
        new StringBuilder("kind,segment,status,start_ms,latency_ms,route,failure,trace_id\n");
    for (MixedSample sample : samples) {
      rows.append(sample.kind())
          .append(',')
          .append(sample.segment())
          .append(',')
          .append(sample.status())
          .append(',')
          .append((sample.startedNanos() - began) / 1_000_000.0)
          .append(',')
          .append(sample.milliseconds())
          .append(',')
          .append(sample.route())
          .append(',')
          .append(sample.failure())
          .append(',')
          .append(sample.traceId())
          .append('\n');
    }
    PerfReport.write(file, rows.toString());
  }

  private static void writeBrowserActorWindows(
      List<List<MixedSample>> userSamples, long began, long beganEpochMillis) {
    var rows = new StringBuilder("actor,first_epoch_ms,last_response_epoch_ms,http_count\n");
    for (int actor = 0; actor < userSamples.size(); actor++) {
      List<MixedSample> samples = List.copyOf(userSamples.get(actor));
      if (samples.isEmpty()) {
        rows.append(actor).append(",,,0\n");
        continue;
      }
      var first = samples.getFirst();
      var last = samples.getLast();
      rows.append(actor)
          .append(',')
          .append(beganEpochMillis + TimeUnit.NANOSECONDS.toMillis(first.startedNanos() - began))
          .append(',')
          .append(
              beganEpochMillis
                  + TimeUnit.NANOSECONDS.toMillis(last.startedNanos() - began)
                  + Math.round(last.milliseconds()))
          .append(',')
          .append(samples.size())
          .append('\n');
    }
    PerfReport.write("g10-actor-windows.csv", rows.toString());
  }

  private static void writeMixedTimeline(
      List<MixedSample> samples, long began, long beganEpochMillis, MixedImportTiming timing) {
    writeMixedHttpSamples("mixed-http-timeline.csv", samples, began);
    if (timing != null) {
      writeMixedImportStages("mixed-import-stages.csv", "import", began, beganEpochMillis, timing);
    }
  }

  private static void writeMixedImportStages(
      String file, String windowName, long began, long beganEpochMillis, MixedImportTiming timing) {
    StringBuilder stages =
        new StringBuilder("began_epoch_ms," + beganEpochMillis + "\nstage,start_ms,finish_ms\n");
    stages
        .append(windowName)
        .append(',')
        .append((timing.startedNanos() - began) / 1_000_000.0)
        .append(',')
        .append((timing.finishedNanos() - began) / 1_000_000.0)
        .append('\n');
    timing
        .stages()
        .forEach(
            (name, window) ->
                stages
                    .append(name)
                    .append(',')
                    .append((window[0] - began) / 1_000_000.0)
                    .append(',')
                    .append((window[1] - began) / 1_000_000.0)
                    .append('\n'));
    PerfReport.write(file, stages.toString());
  }

  private static double nearestRank(List<Double> sorted, double quantile) {
    if (sorted.isEmpty()) {
      return Double.NaN;
    }
    int index = (int) Math.ceil(quantile * sorted.size()) - 1;
    return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
  }

  private static final List<String> MIXED_KINDS =
      List.of("목록", "검색", "홈", "홈 달력", "알림 건수", "등록", "수정", "계약", "방문", "검색 건수", "정확 건수");

  private static boolean mixedKindExpected(String kind) {
    boolean propertyFePaths = Boolean.parseBoolean(env("PERF_PROPERTY_FE_PATHS", "false"));
    boolean measureCount = intEnv("PERF_MIXED_POST_IMPORT_ACTIONS", 0) > 0;
    boolean customerBody = Boolean.parseBoolean(env("PERF_CUSTOMER_POST_READ", "false"));
    boolean countLimit = intEnv("PERF_COUNT_LIMIT", 0) > 0;
    return switch (kind) {
      case "검색 건수" -> propertyFePaths || measureCount;
      case "정확 건수" -> countLimit && (propertyFePaths || measureCount && customerBody);
      case "홈 달력", "알림 건수" -> propertyFePaths;
      case "계약", "수정", "방문" -> Boolean.parseBoolean(env("PERF_BUSINESS_MIX", "false"));
      default -> true;
    };
  }

  private static double mixedP95Limit(String kind) {
    return switch (kind) {
      case "목록", "홈", "홈 달력", "알림 건수", "계약", "방문" -> 300;
      default -> 500;
    };
  }

  private boolean reportOverlapPhases(List<MixedSample> samples, MixedImportTiming timing) {
    PerfReport.section("대형 사무소 CSV 반입 겹침 구간");
    PerfReport.line("- 구간은 요청 시작 시각 기준이며, 겹침은 반입 업로드 시작부터 실행 종료까지다. 분위수는 최근접 순위법.");
    PerfReport.line(
        "| 구간 | 종류 | 대상 | 요청 | 실패 | p50(ms) | p95(ms) | p99(ms) | 판정 |\n"
            + "|---|---|---|---|---|---|---|---|---|");
    boolean passed = true;
    var json = new StringBuilder("[\n");
    boolean first = true;
    for (String phase : List.of("before", "overlap", "after")) {
      for (String kind : MIXED_KINDS) {
        List<String> scopes = new ArrayList<>(List.of("대형", "전체"));
        samples.stream()
            .filter(s -> s.kind().equals(kind))
            .map(MixedSample::segment)
            .distinct()
            .sorted()
            .forEach(scopes::add);
        samples.stream()
            .filter(s -> s.kind().equals(kind))
            .map(s -> s.segment() + " " + s.route())
            .distinct()
            .sorted()
            .forEach(scopes::add);
        for (String scope : scopes) {
          var group =
              samples.stream()
                  .filter(s -> s.kind().equals(kind))
                  .filter(
                      s ->
                          scope.equals("전체")
                              || scope.equals("대형") && s.segment().endsWith("대형")
                              || s.segment().equals(scope)
                              || (s.segment() + " " + s.route()).equals(scope))
                  .filter(s -> mixedPhase(s, timing).equals(phase))
                  .toList();
          if (group.isEmpty()) {
            if (!phase.equals("before")
                && mixedKindExpected(kind)
                && (scope.equals("대형") || scope.equals("전체"))) {
              passed = false;
              PerfReport.line(
                  String.format(
                      "| %s | %s | %s | 0 | 0 | - | - | - | 표본 없음 미달 |", phase, kind, scope));
              json.append(first ? "" : ",\n")
                  .append(
                      String.format(
                          "{\"phase\":\"%s\",\"kind\":\"%s\",\"scope\":\"%s\",\"requests\":0}",
                          phase, kind, scope));
              first = false;
            }
            continue;
          }
          long failed = group.stream().filter(s -> !mixedSucceeded(s)).count();
          long limited = group.stream().filter(s -> s.status() == 429).count();
          var times =
              group.stream()
                  .filter(ScalePerformanceTest::mixedSucceeded)
                  .map(MixedSample::milliseconds)
                  .sorted()
                  .toList();
          double p50 = nearestRank(times, 0.50);
          double p95 = nearestRank(times, 0.95);
          double p99 = nearestRank(times, 0.99);
          boolean within =
              failed < group.size() * 0.001 && p95 <= mixedP95Limit(kind) && p99 <= 1000;
          passed &= within;
          PerfReport.line(
              String.format(
                  "| %s | %s | %s | %d | %d | %.1f | %.1f | %.1f | %s |",
                  phase, kind, scope, group.size(), failed, p50, p95, p99, within ? "통과" : "미달"));
          json.append(first ? "" : ",\n")
              .append(
                  String.format(
                      "{\"phase\":\"%s\",\"kind\":\"%s\",\"scope\":\"%s\",\"requests\":%d,"
                          + "\"errors\":%d,\"rate_limited\":%d,\"p50_ms\":%.1f,\"p95_ms\":%.1f,"
                          + "\"p99_ms\":%.1f}",
                      phase, kind, scope, group.size(), failed, limited, p50, p95, p99));
          first = false;
        }
      }
    }
    PerfReport.write("mixed-overlap-summary.json", json.append("\n]\n").toString());
    return passed || !Boolean.parseBoolean(env("PERF_OVERLAP_ENFORCE", "false"));
  }

  private record MixedPlan(
      int action,
      boolean propertyCount,
      boolean exactCount,
      int match,
      String segment,
      String kind,
      String route) {}

  private static MixedPlan mixedPlan(int user, int n, String officeScope, boolean businessMix) {
    String customerList =
        Boolean.parseBoolean(env("PERF_CUSTOMER_SLICE", "false"))
            ? "/api/customers/slice"
            : "/api/customers";
    boolean measureCount = businessMix && intEnv("PERF_MIXED_POST_IMPORT_ACTIONS", 0) > 0;
    boolean customerBody = Boolean.parseBoolean(env("PERF_CUSTOMER_POST_READ", "false"));
    boolean propertyFePaths = Boolean.parseBoolean(env("PERF_PROPERTY_FE_PATHS", "false"));
    int countLimit = intEnv("PERF_COUNT_LIMIT", 0);
    int action = (user + n) % (measureCount ? 13 : (businessMix ? 12 : 10));
    boolean propertyCount = propertyFePaths && action == 6;
    boolean exactCount =
        countLimit > 0 && (propertyCount || action == 12 && customerBody) && n % 3 == 2;
    int match = exactCount ? (n / 3) % 3 : matchClass(n);
    String segment =
        switch (action) {
              case 0 -> businessMix ? "계약" : "매물";
              case 3, 4, 7, 9, 10, 12 -> "고객";
              case 8 -> "홈";
              case 11 -> "방문";
              default -> "매물";
            }
            + " "
            + officeScope;
    String kind =
        switch (action) {
          case 0 -> businessMix ? "계약" : "목록";
          case 1, 2, 3, 4 -> "목록";
          case 5, 7 -> "검색";
          case 6 -> propertyCount ? (exactCount ? "정확 건수" : "검색 건수") : "검색";
          case 8 -> propertyFePaths ? new String[] {"홈", "홈 달력", "알림 건수"}[n % 3] : "홈";
          case 9 -> "등록";
          case 10 -> "수정";
          case 12 -> exactCount ? "정확 건수" : "검색 건수";
          default -> "방문";
        };
    String route =
        switch (action) {
          case 0 -> businessMix ? "GET /api/contracts" : "GET /api/properties";
          case 3, 4 -> (customerBody ? "POST " : "GET ") + customerList;
          case 7, 12 ->
              (customerBody ? "POST " : "GET ")
                  + (action == 12 && customerBody ? "/api/customers/count" : customerList)
                  + (n % 2 == 0 ? " keyword-only" : " keyword-with-OTHER")
                  + (action == 12 && customerBody && countLimit > 0
                      ? (exactCount ? " exact" : " limit")
                      : "")
                  + (countLimit > 0 ? " " + MATCH_CLASS_LABELS[match] : "");
          case 5, 6 ->
              propertyFePaths
                  ? (propertyCount
                          ? "POST /api/properties/count" + (exactCount ? " exact" : " limit")
                          : "POST /api/properties/slice")
                      + (countLimit > 0 ? " " + MATCH_CLASS_LABELS[match] : "")
                  : "GET /api/properties";
          case 8 ->
              propertyFePaths
                  ? new String[] {
                        "GET /api/home?todayVisitLimit",
                        "GET /api/home/calendar?visitLimit",
                        "GET /api/notifications?unreadOnly"
                      }
                      [n % 3]
                  : "GET /api/home";
          case 9 -> "POST /api/customers";
          case 10 -> "PATCH /api/customers/{customerId}";
          case 11 -> "GET /api/visit-coordinations";
          default -> "GET /api/properties";
        };
    return new MixedPlan(action, propertyCount, exactCount, match, segment, kind, route);
  }

  private MixedSample mixedRequest(
      Cookie cookie,
      long memberId,
      int user,
      int n,
      String officeScope,
      boolean realHttp,
      MixedFailureRecorder failures,
      long updateCustomer,
      long updateVersion) {
    String customerList =
        Boolean.parseBoolean(env("PERF_CUSTOMER_SLICE", "false"))
            ? "/api/customers/slice"
            : "/api/customers";
    boolean businessMix = updateCustomer != 0;
    boolean customerBody = Boolean.parseBoolean(env("PERF_CUSTOMER_POST_READ", "false"));
    boolean propertyFePaths = Boolean.parseBoolean(env("PERF_PROPERTY_FE_PATHS", "false"));
    int countLimit = intEnv("PERF_COUNT_LIMIT", 0);
    MixedPlan plan = mixedPlan(user, n, officeScope, businessMix);
    int action = plan.action();
    boolean propertyCount = plan.propertyCount();
    boolean exactCount = plan.exactCount();
    int match = plan.match();
    String segment = plan.segment();
    String kind = plan.kind();
    MockHttpServletRequestBuilder request =
        switch (action) {
          case 0 -> as(businessMix ? "/api/contracts" : "/api/properties", cookie);
          case 1, 2 -> as("/api/properties", cookie);
          case 3, 4 ->
              customerBody
                  ? customerBodyRead(cookie, customerList, "", true)
                  : as(customerList, cookie);
          case 5, 6 ->
              propertyFePaths
                  ? propertyBodyRead(
                      cookie,
                      countLimit > 0
                          ? propertyMatchKeyword(officeScope, match)
                          : "가상매물 " + (n % 20),
                      propertyCount,
                      exactCount ? 0 : countLimit)
                  : as("/api/properties", cookie).param("keyword", "가상매물 " + (n % 20));
          case 7, 12 ->
              customerKeywordRead(
                  cookie,
                  customerList,
                  n,
                  action == 12,
                  customerBody,
                  exactCount ? 0 : countLimit,
                  countLimit > 0,
                  match,
                  officeScope);
          case 8 -> as(propertyFePaths ? homeFePath(n) : "/api/home", cookie);
          case 10 ->
              patch("/api/customers/{customerId}", updateCustomer)
                  .cookie(cookie, xsrf())
                  .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
                  .header("If-Match", Long.toString(updateVersion))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"memo\":\"합성 수정 " + n + "\"}");
          case 11 -> as("/api/visit-coordinations", cookie);
          default ->
              post("/api/customers")
                  .cookie(cookie, xsrf())
                  .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      """
                      {"isCorporation":false,"name":"합성등록 %d-%d","managingMembershipId":%d,
                       "dataSource":"합성 계측","processingBasis":"CONSENT","dataPurpose":"성능 시험",
                       "retentionUntil":"%s"}
                      """
                          .formatted(user, n, memberId, java.time.LocalDate.now().plusYears(2)));
        };
    String route = plan.route();
    long started = System.nanoTime();
    try {
      MixedResult result;
      if (realHttp) {
        result = mixedHttp(request);
      } else {
        var response =
            mockMvc
                .perform(request.with(remote("192.0.2." + (1 + user % 250))))
                .andReturn()
                .getResponse();
        result =
            new MixedResult(
                response.getStatus(), response.getHeader(TraceIdFilter.RESPONSE_HEADER));
      }
      return new MixedSample(
          kind,
          segment,
          result.status(),
          started,
          (System.nanoTime() - started) / 1_000_000.0,
          route,
          result.status() >= 500 ? failures.describe(result.traceId()) : "",
          java.util.Objects.toString(result.traceId(), ""));
    } catch (Exception e) {
      return new MixedSample(
          kind,
          segment,
          0,
          started,
          (System.nanoTime() - started) / 1_000_000.0,
          route,
          MixedFailureRecorder.classify(e),
          "");
    }
  }

  private static final String[] MATCH_CLASS_LABELS = {"match-many", "match-few", "match-none"};
  private static final String[] PROPERTY_MATCH_KEYWORDS = {"가상매물", "-9999", "없는매물"};

  private static String propertyMatchKeyword(String scope, int match) {
    if (phaseCoverageEnabled() && match == 1) {
      return switch (scope) {
        case "일반" -> "-998";
        case "중형" -> intEnv("PERF_MID_PROPERTIES", 10_000) <= 1_000 ? "-998" : "-9998";
        default -> intEnv("PERF_LARGE_PROPERTIES", 100_000) < 100_000 ? "-9998" : "-9999";
      };
    }
    return PROPERTY_MATCH_KEYWORDS[match];
  }

  private static String customerMatchKeyword(String scope, int n, int match) {
    if (phaseCoverageEnabled() && !scope.equals("대형")) {
      return switch (match) {
        case 0 -> "가상고객 1";
        case 1 ->
            scope.equals("일반") || intEnv("PERF_MID_CUSTOMERS", 10_000) <= 1_000
                ? "가상고객 990"
                : "가상고객 9999";
        default -> "없는고객";
      };
    }
    return switch (match) {
      case 0 -> n % 2 != 0 || (n / 6) % 2 == 1 ? "가상고객 12" : "가상고객 1";
      case 1 -> "가상고객 19999";
      default -> "없는고객";
    };
  }

  private static int matchClass(int n) {
    return (n / 2) % 3;
  }

  private MockHttpServletRequestBuilder customerKeywordRead(
      Cookie cookie,
      String customerList,
      int n,
      boolean count,
      boolean useBody,
      int limit,
      boolean matchClasses,
      int match,
      String officeScope) {
    boolean other = n % 2 != 0;
    String keyword = customerMatchKeyword(officeScope, n, matchClasses ? match : 0);
    if (useBody) {
      String criteria = "\"keyword\":\"" + keyword + "\"" + (other ? ",\"role\":\"OTHER\"" : "");
      if (count) {
        return countBodyRead(cookie, "/api/customers/count", criteria, limit);
      }
      return customerBodyRead(cookie, customerList, criteria, true);
    }
    var request = as(customerList, cookie).param("keyword", keyword);
    return other ? request.param("role", "OTHER") : request;
  }

  private static MockHttpServletRequestBuilder propertyBodyRead(
      Cookie cookie, String keyword, boolean count, int limit) {
    String criteria = "\"keyword\":\"" + keyword + "\"";
    return count
        ? countBodyRead(cookie, "/api/properties/count", criteria, limit)
        : customerBodyRead(cookie, "/api/properties/slice", criteria, true);
  }

  private static MockHttpServletRequestBuilder countBodyRead(
      Cookie cookie, String path, String criteria, int limit) {
    return post(path)
        .cookie(cookie, xsrf())
        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
        .contentType(MediaType.APPLICATION_JSON)
        .content(
            "{\"criteria\":{" + criteria + "}" + (limit > 0 ? ",\"limit\":" + limit : "") + "}");
  }

  private static MockHttpServletRequestBuilder customerBodyRead(
      Cookie cookie, String path, String criteria, boolean paged) {
    return post(path)
        .cookie(cookie, xsrf())
        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
        .contentType(MediaType.APPLICATION_JSON)
        .content(
            "{\"criteria\":{" + criteria + "}" + (paged ? ",\"page\":0,\"size\":25" : "") + "}");
  }

  private static MockHttpServletRequestBuilder customerSliceRead(
      Cookie cookie, String criteria, int page) {
    return post("/api/customers/slice")
        .cookie(cookie, xsrf())
        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"criteria\":{" + criteria + "},\"page\":" + page + ",\"size\":25}");
  }

  private static Cookie xsrf() {
    return new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE);
  }

  private MixedResult mixedHttp(MockHttpServletRequestBuilder builder) throws Exception {
    var response =
        http.send(httpRequest(builder, HTTP_TIMEOUT), HttpResponse.BodyHandlers.discarding());
    return new MixedResult(
        response.statusCode(),
        response.headers().firstValue(TraceIdFilter.RESPONSE_HEADER).orElse(null));
  }

  private static final List<String> LEGACY_KEYWORD_ROUTES =
      List.of("GET /api/customers", "POST /api/customers/search");

  private record LegacyKeywordSample(
      String route, int status, long start, double milliseconds, String traceId) {}

  private List<LegacyKeywordSample> probeLegacyKeywords(
      Cookie cookie, ImportRequestWindow window, java.util.concurrent.CountDownLatch before)
      throws Exception {
    var requests =
        List.of(
            as("/api/customers", cookie).param("keyword", "가상고객 12").param("size", "25"),
            customerBodyRead(cookie, "/api/customers/search", "\"keyword\":\"가상고객 12\"", true));
    var samples = new ArrayList<LegacyKeywordSample>();
    for (var request : requests) {
      samples.add(probeLegacyKeyword(request));
    }
    before.countDown();
    window.started.get(120, TimeUnit.SECONDS);
    while (!window.finished.isDone()) {
      for (var request : requests) {
        samples.add(probeLegacyKeyword(request));
      }
      Thread.sleep(750);
    }
    for (var request : requests) {
      samples.add(probeLegacyKeyword(request));
    }
    return samples;
  }

  private LegacyKeywordSample probeLegacyKeyword(MockHttpServletRequestBuilder builder) {
    HttpRequest request = httpRequest(builder, HTTP_TIMEOUT);
    String route = request.method() + " " + request.uri().getPath();
    long start = System.nanoTime();
    try {
      var result = importResponse(request);
      return new LegacyKeywordSample(
          route,
          result.statusCode(),
          start,
          (System.nanoTime() - start) / 1_000_000.0,
          traceId(result));
    } catch (IOException e) {
      return new LegacyKeywordSample(
          route, 0, start, (System.nanoTime() - start) / 1_000_000.0, "");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("구 고객 검색 HTTP 시험이 중단됐습니다.", e);
    }
  }

  private static boolean judgeLegacyKeywords(
      List<LegacyKeywordSample> samples, long began, MixedImportTiming timing) {
    var raw = new StringBuilder("phase,route,status,start_ms,latency_ms,trace_id\n");
    var byPhase = new java.util.HashMap<String, List<LegacyKeywordSample>>();
    for (var sample : samples) {
      String phase =
          sample.start() < timing.startedNanos()
              ? "before"
              : sample.start() <= timing.finishedNanos() ? "overlap" : "after";
      byPhase.computeIfAbsent(phase, ignored -> new ArrayList<>()).add(sample);
      raw.append(
              String.join(
                  ",",
                  phase,
                  sample.route(),
                  String.valueOf(sample.status()),
                  String.valueOf((sample.start() - began) / 1_000_000.0),
                  String.valueOf(sample.milliseconds()),
                  sample.traceId()))
          .append('\n');
    }
    PerfReport.write("mixed-legacy-keyword-http.csv", raw.toString());
    PerfReport.section("구 고객 검색 HTTP 경로 (SD-082)");
    PerfReport.line(
        "| 구간 | 경로 | 표본 | 첫 요청(ms) | p95(ms) | p99(ms) | 판정 |\n" + "|---|---|---|---|---|---|---|");
    boolean passed = true;
    for (String phase : List.of("before", "overlap", "after")) {
      for (String route : LEGACY_KEYWORD_ROUTES) {
        var group =
            byPhase.getOrDefault(phase, List.of()).stream()
                .filter(sample -> route.equals(sample.route()))
                .toList();
        var times = group.stream().map(LegacyKeywordSample::milliseconds).sorted().toList();
        double first = group.isEmpty() ? Double.NaN : group.getFirst().milliseconds();
        double p95 = nearestRank(times, 0.95);
        double p99 = nearestRank(times, 0.99);
        boolean within =
            p95 <= SEARCH_P95_LIMIT_MS
                && p99 <= 1000
                && first <= 1000
                && group.stream()
                    .allMatch(sample -> sample.status() == 200 && !sample.traceId().isBlank());
        passed &= within;
        PerfReport.line(
            String.format(
                "| %s | %s | %d | %.1f | %.1f | %.1f | %s |",
                phase, route, group.size(), first, p95, p99, within ? "통과" : "미달"));
      }
    }
    return passed;
  }

  private HttpRequest httpRequest(MockHttpServletRequestBuilder builder, Duration timeout) {
    var source = builder.buildRequest(mockMvc.getDispatcherServlet().getServletContext());
    var uri =
        new StringBuilder("http://127.0.0.1:").append(httpPort).append(source.getRequestURI());
    String delimiter = "?";
    for (var parameter : source.getParameterMap().entrySet()) {
      for (String value : parameter.getValue()) {
        uri.append(delimiter)
            .append(URLEncoder.encode(parameter.getKey(), StandardCharsets.UTF_8))
            .append('=')
            .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
        delimiter = "&";
      }
    }
    var request = httpRequest(URI.create(uri.toString()), timeout, source.getCookies());
    for (String header : List.of("Content-Type", "X-XSRF-TOKEN", "If-Match")) {
      String value = source.getHeader(header);
      if (value != null) {
        request.header(header, value);
      }
    }
    byte[] body = source.getContentAsByteArray();
    return request
        .method(
            source.getMethod(),
            body == null || body.length == 0
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body))
        .build();
  }

  private static HttpRequest.Builder httpRequest(URI uri, Duration timeout, Cookie... cookies) {
    var cookieHeader = new java.util.StringJoiner("; ");
    for (Cookie cookie : cookies) {
      cookieHeader.add(cookie.getName() + "=" + cookie.getValue());
    }
    return HttpRequest.newBuilder(uri).timeout(timeout).header("Cookie", cookieHeader.toString());
  }

  private HttpResponse<byte[]> upload(
      Cookie cookie, String fileName, byte[] content, String targetType) throws Exception {
    String boundary = "sairo-perf-" + UUID.randomUUID();
    String parts =
        "--"
            + boundary
            + "\r\nContent-Disposition: form-data; name=\"targetType\"\r\n\r\n"
            + targetType
            + "\r\n--"
            + boundary
            + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
            + fileName
            + "\"\r\nContent-Type: application/octet-stream\r\n\r\n";
    var body =
        HttpRequest.BodyPublishers.concat(
            HttpRequest.BodyPublishers.ofString(parts, StandardCharsets.UTF_8),
            HttpRequest.BodyPublishers.ofByteArray(content),
            HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));
    var request =
        httpRequest(
                URI.create("http://127.0.0.1:" + httpPort + "/api/import-batches"),
                HTTP_TIMEOUT,
                cookie,
                xsrf())
            .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .POST(body)
            .build();
    return importResponse(request);
  }

  private HttpResponse<byte[]> importResponse(HttpRequest request)
      throws IOException, InterruptedException {
    return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
  }

  private static JsonNode importJson(HttpResponse<byte[]> response) throws Exception {
    require(response, 200);
    return IMPORT_JSON.readTree(response.body());
  }

  private static void require(HttpResponse<byte[]> response, int status) {
    if (response.statusCode() != status) {
      throw new IllegalStateException(
          response.request().method()
              + " "
              + response.request().uri().getPath()
              + " 응답 상태 "
              + response.statusCode()
              + ": "
              + abbreviate(new String(response.body(), StandardCharsets.UTF_8)));
    }
  }

  private static String customerMapping() {
    return "{\"sourceSystem\":\"시험이전\",\"mappings\":["
        + "{\"sourceColumn\":\"고객번호\",\"targetField\":\"customerSourceId\"},"
        + "{\"sourceColumn\":\"성명\",\"targetField\":\"customerName\"},"
        + "{\"sourceColumn\":\"연락처\",\"targetField\":\"customerPhone\"},"
        + "{\"sourceColumn\":\"이메일\",\"targetField\":\"customerEmail\"},"
        + "{\"sourceColumn\":\"메모\",\"targetField\":\"customerMemo\"}]}";
  }

  private static String propertyMapping() {
    return "{\"sourceSystem\":\"시험이전\",\"mappings\":["
        + "{\"sourceColumn\":\"매물번호\",\"targetField\":\"propertySourceId\"},"
        + "{\"sourceColumn\":\"매물명\",\"targetField\":\"propertyName\"},"
        + "{\"sourceColumn\":\"주소\",\"targetField\":\"propertyAddress\"},"
        + "{\"sourceColumn\":\"상세주소\",\"targetField\":\"propertyAddressDetail\"},"
        + "{\"sourceColumn\":\"전용면적(평)\",\"targetField\":\"exclusiveAreaSqm\"}]}";
  }

  private List<List<Object>> customerRows(String prefix, int from, int count) {
    List<List<Object>> rows = new ArrayList<>();
    rows.add(SpreadsheetFixtures.row("고객번호", "성명", "연락처", "이메일", "메모"));
    for (int i = from; i < from + count; i++) {
      rows.add(
          SpreadsheetFixtures.row(
              prefix + i,
              "가상고객 " + (i % 20000),
              "000-"
                  + String.format("%04d", 5000 + i / 10000)
                  + "-"
                  + String.format("%04d", i % 10000),
              "",
              ""));
    }
    return rows;
  }

  private List<List<Object>> propertyRows(String prefix, int count) {
    List<List<Object>> rows = new ArrayList<>();
    rows.add(SpreadsheetFixtures.row("매물번호", "매물명", "주소", "상세주소", "전용면적(평)"));
    for (int i = 0; i < count; i++) {
      rows.add(
          SpreadsheetFixtures.row(
              prefix + i,
              "이전매물 " + i,
              "가상시 가상구 가상로 " + (1 + i * 3 % 60000) + "번지",
              (i % 9 + 1) + "0" + (i % 5 + 1) + "호",
              20 + i % 40));
    }
    return rows;
  }

  private byte[] csv(List<List<Object>> rows) {
    StringBuilder builder = new StringBuilder();
    for (List<Object> row : rows) {
      for (int i = 0; i < row.size(); i++) {
        builder.append(i == 0 ? "" : ",").append(row.get(i));
      }
      builder.append('\n');
    }
    return builder.toString().getBytes(StandardCharsets.UTF_8);
  }

  @Test
  @Order(4)
  void importMigration() {
    guard(
        "importMigration",
        () -> {
          IMPORT_STEPS.clear();
          PREVIEW_ATTEMPTS.clear();
          PerfReport.section("데이터 이전");
          PerfReport.line(
              "한 시트의 행 수 상한은 10,000행이고 월 실행 한도는 5회이므로 한 번의 이전은 최대 10,000행이다."
                  + " 아래 시험 행 수는 "
                  + IMPORT_ROWS
                  + "행이다. 자료 이전 작업자는 "
                  + importJobExecutor.getClass().getSimpleName()
                  + "이다.\n");
          PerfReport.line("| 단계 | 시간(ms) | 힙 | 비고 |\n|---|---|---|---|");
          jdbc.update(
              "UPDATE import_batch SET executed_at = executed_at - interval '40 days',"
                  + " cancellable_until = cancellable_until - interval '40 days' WHERE office_id ="
                  + " ? AND executed_at IS NOT NULL",
              fixture.largeOffice);
          Cookie owner = ownerLarge;
          int half = IMPORT_ROWS / 2;
          var customerA = customerRows("IMP-A-", 0, IMPORT_ROWS);
          runImport(
              "customer-csv",
              owner,
              "고객A.csv",
              csv(customerA),
              customerA,
              "CUSTOMER",
              customerMapping(),
              IMPORT_ROWS,
              null);
          var customerB =
              concat(
                  customerRows("IMP-A-", 0, half),
                  customerRows("IMP-B-", IMPORT_ROWS, IMPORT_ROWS - half));
          runImport(
              "customer-xlsx",
              owner,
              "고객B.xlsx",
              SpreadsheetFixtures.xlsx(SpreadsheetFixtures.sheets("Sheet1", customerB)),
              customerB,
              "CUSTOMER",
              customerMapping(),
              IMPORT_ROWS - half,
              "IMP-A-");
          var propertyC = propertyRows("IMP-P-", IMPORT_ROWS);
          runImport(
              "property-xls",
              owner,
              "매물C.xls",
              SpreadsheetFixtures.xls(SpreadsheetFixtures.sheets("Sheet1", propertyC)),
              propertyC,
              "PROPERTY",
              propertyMapping(),
              IMPORT_ROWS,
              null);
          judgeImportSteps("standalone", 3, 0);
        });
  }

  private static List<List<Object>> concat(List<List<Object>> first, List<List<Object>> second) {
    List<List<Object>> rows = new ArrayList<>(first);
    rows.addAll(second.subList(1, second.size()));
    return rows;
  }

  private void runImport(
      String name,
      Cookie cookie,
      String fileName,
      byte[] content,
      List<List<Object>> sourceRows,
      String type,
      String mapping,
      int expectedSucceeded,
      String importedPrefix)
      throws Exception {
    runImport(
        name,
        cookie,
        fileName,
        content,
        sourceRows,
        type,
        mapping,
        IMPORT_ROWS,
        expectedSucceeded,
        importedPrefix,
        null,
        null);
  }

  private void runMixedCustomerImports(
      Cookie cookie, Map<String, long[]> stages, MixedCsv firstCsv, ImportRequestWindow window)
      throws Exception {
    for (int offset = 0; offset < IMPORT_ROWS; offset += SpreadsheetParser.MAX_ROWS) {
      int rows = Math.min(SpreadsheetParser.MAX_ROWS, IMPORT_ROWS - offset);
      String suffix =
          IMPORT_ROWS > SpreadsheetParser.MAX_ROWS
              ? "-" + (offset / SpreadsheetParser.MAX_ROWS + 1)
              : "";
      MixedCsv csv = offset == 0 ? firstCsv : prepareCustomerCsv("MIXED-IMP-", offset, rows);
      runImport(
          "mixed-customer-csv" + suffix,
          cookie,
          "혼합부하고객" + suffix + ".csv",
          csv.file(),
          csv.rows(),
          "CUSTOMER",
          customerMapping(),
          rows,
          rows,
          null,
          stages,
          window);
    }
  }

  private void runImport(
      String name,
      Cookie cookie,
      String fileName,
      byte[] content,
      List<List<Object>> sourceRows,
      String type,
      String mapping,
      int inputRows,
      int expectedSucceeded,
      String importedPrefix,
      Map<String, long[]> stages,
      ImportRequestWindow window)
      throws Exception {
    var uploaded = new JsonNode[1];
    recordedStage(
        stages,
        name + ".upload",
        "파일 " + content.length / 1024 + "KB",
        () -> {
          if (window != null) {
            window.beforeUpload();
          }
          uploaded[0] = importJson(upload(cookie, fileName, content, type));
        });
    long batchId = uploaded[0].path("batchId").longValue();
    recordImportMapping(
        stages,
        name,
        stages == null ? "standalone-import" : "large-import",
        cookie,
        uploaded[0],
        mapping,
        inputRows,
        fixture.largeOffice());
    recordedStage(
        stages,
        name + ".preview-page0",
        "",
        () ->
            previewUntilServed(
                "large-import",
                "/api/import-batches/" + batchId + "/preview?page=0&size=100",
                cookie,
                mixedBegan,
                new PreviewExpectation(
                    0, sourceRows, expectedSucceeded, importedPrefix, fixture.largeOffice())));
    recordedStage(
        stages,
        name + ".preview-last",
        "",
        () ->
            previewUntilServed(
                "large-import-last",
                "/api/import-batches/"
                    + batchId
                    + "/preview?page="
                    + ((inputRows - 1) / 100)
                    + "&size=100",
                cookie,
                mixedBegan,
                new PreviewExpectation(
                    (inputRows - 1) / 100,
                    sourceRows,
                    expectedSucceeded,
                    importedPrefix,
                    fixture.largeOffice())));
    recordedStage(
        stages,
        name + ".execute",
        "",
        () -> {
          var request =
              AuthFlowSupport.withCsrf(
                  post("/api/import-batches/" + batchId + "/execute")
                      .contentType(MediaType.APPLICATION_JSON)
                      .cookie(cookie));
          long executeStarted = System.nanoTime();
          var executionRequest =
              httpRequest(request, Duration.ofSeconds(IMPORT_EXPORT_LIMIT_SECONDS));
          if (importJobExecutor instanceof AsyncImportJobExecutor) {
            var accepted =
                observeImportBatch(batchId, "accepted", 0, executeStarted, executionRequest);
            if (!accepted.path("status").asText().equals("EXECUTING")) {
              throw new IllegalStateException("비동기 자료 이전이 실행 중 상태로 접수되지 않았습니다.");
            }
            awaitImportCompleted(batchId, cookie, executeStarted);
          } else {
            require(importResponse(executionRequest), 200);
          }
          if (window != null) {
            window.afterExecute();
          }
        });
    ThrowingRunnable validate =
        () -> {
          Map<String, Object> row =
              jdbc.queryForMap(
                  "SELECT status, succeeded_count, failed_count FROM import_batch WHERE id = ?",
                  batchId);
          Map<String, Object> effects =
              jdbc.queryForMap(
                  "SELECT count(*) FILTER (WHERE result = 'SKIPPED') AS skipped, count(*) AS total_rows,"
                      + " extract(epoch FROM min(created_at)) AS first_write_epoch,"
                      + " extract(epoch FROM max(created_at)) AS last_write_epoch"
                      + " FROM import_row_result WHERE batch_id = ?",
                  batchId);
          long skipped = ((Number) effects.get("skipped")).longValue();
          if (window != null) {
            IMPORT_VERIFICATIONS.add(
                batchId
                    + ","
                    + row.get("status")
                    + ","
                    + expectedSucceeded
                    + ","
                    + row.get("succeeded_count")
                    + ","
                    + row.get("failed_count")
                    + ","
                    + skipped
                    + ","
                    + effects.get("total_rows")
                    + ","
                    + effects.get("first_write_epoch")
                    + ","
                    + effects.get("last_write_epoch")
                    + ","
                    + Instant.now());
          }
          PerfReport.line(
              "> `"
                  + name
                  + "` 실행 결과: 상태 "
                  + row.get("status")
                  + ", 성공 "
                  + row.get("succeeded_count")
                  + ", 실패 "
                  + row.get("failed_count")
                  + ", 제외 "
                  + skipped);
          if (!"COMPLETED".equals(row.get("status"))
              || !Integer.valueOf(expectedSucceeded).equals(row.get("succeeded_count"))
              || !Integer.valueOf(0).equals(row.get("failed_count"))
              || skipped != inputRows - expectedSucceeded) {
            throw new IllegalStateException("이전 결과가 준비한 신규·중복 행 구성과 다릅니다.");
          }
        };
    if (window == null) {
      validate.run();
    } else {
      window.validations.add(validate);
    }
  }

  private void awaitImportCompleted(long batchId, Cookie cookie, long executeStarted)
      throws Exception {
    long deadline = executeStarted + TimeUnit.SECONDS.toNanos(IMPORT_EXPORT_LIMIT_SECONDS);
    for (int poll = 1; ; poll++) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        throw new IllegalStateException("자료 이전 완료 대기 시간을 초과했습니다.");
      }
      var request =
          httpRequest(
              as("/api/import-batches/" + batchId, cookie),
              Duration.ofNanos(Math.min(remaining, HTTP_TIMEOUT.toNanos())));
      var body = observeImportBatch(batchId, "poll", poll, executeStarted, request);
      String status = body.path("status").asText();
      if (status.equals("COMPLETED")) {
        return;
      }
      if (!status.equals("EXECUTING")) {
        throw new IllegalStateException("비동기 자료 이전을 완료하지 못했습니다. 상태 " + status);
      }
      Thread.sleep(2000); // FE 자료 이전 상세와 동일한 간격으로 다시 조회한다.
    }
  }

  private JsonNode observeImportBatch(
      long batchId, String event, int poll, long executeStarted, HttpRequest request)
      throws Exception {
    HttpResponse<byte[]> response = null;
    JsonNode body = null;
    try {
      response = importResponse(request);
      body = importJson(response);
      if (body.path("batchId").asLong() != batchId
          || body.path("officeId").asLong() != fixture.largeOffice()) {
        throw new IllegalStateException("다른 자료 이전 배치 또는 사무소의 실행 응답을 받았습니다.");
      }
      return body;
    } finally {
      long observed = System.nanoTime();
      IMPORT_COMPLETION_POLLS.add(
          batchId
              + ","
              + event
              + ","
              + poll
              + ","
              + (response == null ? 0 : response.statusCode())
              + ","
              + (body == null ? "" : body.path("status").asText())
              + ","
              + (observed - executeStarted) / 1_000_000.0
              + ","
              + (observed - mixedBegan) / 1_000_000.0
              + ","
              + (body == null ? "" : body.path("executedAt").asText(""))
              + ","
              + traceId(response));
    }
  }

  private void runPreviewOnly(Cookie cookie, long officeId, int slot, long began, MixedCsv csv)
      throws Exception {
    int rows = csv.dataRows();
    var batch = importJson(upload(cookie, "동시미리보기" + slot + ".csv", csv.file(), "CUSTOMER"));
    long batchId = batch.path("batchId").longValue();
    String who = "mid-" + slot;
    recordImportMapping(null, who, who, cookie, batch, customerMapping(), rows, officeId);
    previewUntilServed(
        who,
        "/api/import-batches/" + batchId + "/preview?page=0&size=100",
        cookie,
        began,
        new PreviewExpectation(0, csv.rows(), -1, null, officeId));
  }

  private record PreviewExpectation(
      int page,
      List<List<Object>> sourceRows,
      int expectedNew,
      String importedPrefix,
      long officeId) {}

  private static final Map<String, String> PREVIEW_TARGETS =
      Map.of(
          "고객번호", "customerSourceId",
          "성명", "customerName",
          "연락처", "customerPhone",
          "매물번호", "propertySourceId",
          "매물명", "propertyName",
          "주소", "propertyAddress",
          "상세주소", "propertyAddressDetail",
          "전용면적(평)", "exclusiveAreaSqm");

  private static boolean sameValue(Object expected, tools.jackson.databind.JsonNode actual) {
    String text = actual == null || actual.isNull() ? "" : actual.asString();
    if (expected instanceof Number number) {
      try {
        return new java.math.BigDecimal(text).compareTo(new java.math.BigDecimal(number.toString()))
            == 0;
      } catch (NumberFormatException e) {
        return false;
      }
    }
    return String.valueOf(expected).equals(text);
  }

  private void verifyPreview(
      String who, tools.jackson.databind.JsonNode body, PreviewExpectation expected) {
    List<List<Object>> sourceRows = expected.sourceRows();
    int page = expected.page();
    int dataRows = sourceRows.size() - 1;
    List<Object> header = sourceRows.get(0);
    var rows = body.get("rows");
    var summary = body.get("summary");
    List<String> problems = new ArrayList<>();
    if (body.get("totalElements").asLong() != dataRows
        || summary.get("rowCount").asInt() != dataRows
        || summary.get("errorRowCount").asInt() != 0
        || expected.expectedNew() >= 0
            && summary.get("newCount").asInt() != expected.expectedNew()) {
      problems.add("총건수 " + body.get("totalElements") + ", 요약 " + summary);
    }
    int expectedSize = Math.max(0, Math.min(100, dataRows - page * 100));
    if (rows.size() != expectedSize) {
      problems.add("행 수 " + rows.size() + "/" + expectedSize);
    }
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < rows.size(); i++) {
      ids.add(String.valueOf(sourceRows.get(Math.min(dataRows, page * 100 + i + 1)).get(0)));
    }
    Map<String, Long> links = new java.util.HashMap<>();
    if (!ids.isEmpty()) {
      List<Object> args = new ArrayList<>();
      args.add(expected.officeId());
      args.addAll(ids);
      jdbc.query(
          "SELECT source_id, target_entity_id FROM import_record_link WHERE office_id = ? AND"
              + " source_system = '시험이전' AND source_id IN ("
              + String.join(",", java.util.Collections.nCopies(ids.size(), "?"))
              + ")",
          rs -> {
            links.put(rs.getString(1), rs.getLong(2));
          },
          args.toArray());
    }
    for (int i = 0; i < rows.size(); i++) {
      var row = rows.get(i);
      int number = page * 100 + i + 2;
      if (row.get("sourceRowNumber").asInt() != number) {
        problems.add("행 번호 " + row.get("sourceRowNumber").asInt() + "/" + number);
        continue;
      }
      List<Object> source = sourceRows.get(number - 1);
      var values = row.get("sourceValues");
      var normalized = row.get("normalizedValues");
      for (int j = 0; j < header.size(); j++) {
        String column = String.valueOf(header.get(j));
        Object cell = source.get(j);
        if (cell instanceof String text && text.isEmpty()) {
          var actual = values == null ? null : values.get(column);
          if (actual != null && !actual.isNull() && !actual.asString().isEmpty()) {
            problems.add("행 " + number + " " + column + " 빈 값");
          }
          continue;
        }
        if (!sameValue(cell, values == null ? null : values.get(column))) {
          problems.add("행 " + number + " 원본 " + column);
        }
        String target = PREVIEW_TARGETS.get(column);
        var mapped = normalized == null || target == null ? null : normalized.get(target);
        if (target == null) {
          problems.add("행 " + number + " 대조 대상 없는 열 " + column);
        } else if (target.equals("customerPhone")) {
          String digits = mapped == null || mapped.isNull() ? "" : mapped.asString();
          if (!digits.replaceAll("\\D", "").equals(cell.toString().replaceAll("\\D", ""))) {
            problems.add("행 " + number + " 정규화 " + target);
          }
        } else if (target.equals("exclusiveAreaSqm")) {
          var sqm =
              new java.math.BigDecimal(cell.toString())
                  .multiply(new java.math.BigDecimal("3.305785"))
                  .setScale(2, java.math.RoundingMode.HALF_UP);
          boolean converted = false;
          for (var conversion : row.get("unitConversions")) {
            converted |=
                target.equals(conversion.get("field").asString())
                    && "PYEONG_TO_SQM".equals(conversion.get("ruleCode").asString())
                    && sameValue(sqm, conversion.get("targetValue"));
          }
          if (!sameValue(sqm, mapped) || !converted) {
            problems.add("행 " + number + " 면적 환산 " + mapped + "/" + sqm);
          }
        } else if (!sameValue(cell, mapped)) {
          problems.add("행 " + number + " 정규화 " + target);
        }
      }
      String id = String.valueOf(source.get(0));
      boolean imported =
          expected.importedPrefix() != null && id.startsWith(expected.importedPrefix());
      String judgement = row.get("duplicateJudgement").asString();
      var matched = row.get("matchedTargetId");
      Long matchedId = matched == null || matched.isNull() ? null : matched.asLong();
      if (imported) {
        if (!"ALREADY_IMPORTED".equals(judgement)
            || links.get(id) == null
            || !links.get(id).equals(matchedId)) {
          problems.add(
              "행 " + number + " 중복 판정 " + judgement + " " + matchedId + "/" + links.get(id));
        }
      } else if (!"NEW".equals(judgement) || matchedId != null || links.containsKey(id)) {
        problems.add("행 " + number + " 신규 판정 " + judgement + " " + matchedId);
      }
    }
    if (!problems.isEmpty()) {
      throw new IllegalStateException(
          who
              + " 미리보기 응답이 올린 파일과 다릅니다: "
              + String.join("; ", problems.subList(0, Math.min(3, problems.size()))));
    }
  }

  private void verifyPreviewFixture(long officeId) {
    Integer existing =
        jdbc.queryForObject(
            "SELECT count(*) FROM customer WHERE office_id = ? AND"
                + " regexp_replace(coalesce(phone, ''), '\\D', '', 'g') LIKE '00050000%'",
            Integer.class, officeId);
    if (existing == null || existing != 0) {
      throw new IllegalStateException("미리보기 사무소 " + officeId + "에 같은 연락처 고객 " + existing + "명");
    }
  }

  private static void writePreviewAttempts() {
    PerfReport.write(
        "mixed-preview-attempts.csv",
        "who,attempt,status,started_ms,elapsed_ms,retry_after_s,trace_id\n"
            + String.join("\n", PREVIEW_ATTEMPTS)
            + "\n");
  }

  private static void writeImportSteps(String label) {
    PerfReport.write(
        label + "-import-steps.csv",
        "who,step,status,total_ms,method,path,trace_id\n" + String.join("\n", IMPORT_STEPS) + "\n");
    if (!IMPORT_COMPLETION_POLLS.isEmpty()) {
      PerfReport.write(
          label + "-import-completion.csv",
          "batch_id,event,poll,status,batch_status,since_execute_ms,since_mixed_start_ms,"
              + "database_executed_at,trace_id\n"
              + String.join("\n", IMPORT_COMPLETION_POLLS)
              + "\n");
    }
  }

  private void judgeImportSteps(String label, int primaryBatches, int previewOffices) {
    String mappingWho = label.equals("mixed") ? "large-import" : "standalone-import";
    if (!label.equals("mixed")) {
      writeImportSteps(label);
    }
    var expectedMapping = new java.util.HashMap<String, Long>();
    var expectedPreview = new java.util.HashMap<String, Long>();
    expectedMapping.put(mappingWho, (long) primaryBatches);
    expectedPreview.put("large-import", (long) primaryBatches);
    expectedPreview.put("large-import-last", (long) primaryBatches);
    for (int slot = 0; slot < previewOffices; slot++) {
      expectedMapping.put("mid-" + slot, 1L);
      expectedPreview.put("mid-" + slot, 1L);
    }
    long limited =
        PREVIEW_ATTEMPTS.stream().filter(line -> "429".equals(line.split(",")[2])).count();
    var attempts =
        PREVIEW_ATTEMPTS.stream()
            .map(line -> line.split(","))
            .filter(cols -> "200".equals(cols[2]))
            .map(cols -> Double.parseDouble(cols[4]))
            .sorted()
            .toList();
    var observedAttempts =
        PREVIEW_ATTEMPTS.stream()
            .map(line -> line.split(","))
            .collect(
                java.util.stream.Collectors.groupingBy(
                    row -> row[0], java.util.stream.Collectors.counting()));
    boolean passed = limited == 0 && observedAttempts.equals(expectedPreview);
    PerfReport.section("CSV 미리보기·매핑 (SD-088, " + label + ")");
    PerfReport.line(
        "- 기준: 시도마다 최종 200, 429·오류 없음, 대기 포함 "
            + IMPORT_STEP_LIMIT_MS / 1000
            + "초 이내. 다른 업무 기준은 별도 판정.");
    PerfReport.line(
        "| 단계 | 요청 | p50(ms) | p95(ms) | p99(ms) | 최대(ms) | 판정 |\n|---|---|---|---|---|---|---|");
    for (String step : List.of("preview", "confirm-mapping", "mapping-suggestion")) {
      var rows =
          IMPORT_STEPS.stream()
              .map(line -> line.split(","))
              .filter(c -> c[1].equals(step))
              .toList();
      var expected = step.equals("preview") ? expectedPreview : expectedMapping;
      var observed =
          rows.stream()
              .collect(
                  java.util.stream.Collectors.groupingBy(
                      row -> row[0], java.util.stream.Collectors.counting()));
      if (!observed.equals(expected)) {
        passed = false;
        PerfReport.line(
            "| "
                + step
                + " | "
                + rows.size()
                + " | - | - | - | - | 표본 불일치 (예상 "
                + new java.util.TreeMap<>(expected)
                + ", 측정 "
                + new java.util.TreeMap<>(observed)
                + ") |");
      }
      if (rows.isEmpty()) {
        continue;
      }
      long bad =
          rows.stream()
              .filter(c -> !"200".equals(c[2]) || !importStepWithinLimit(Double.parseDouble(c[3])))
              .count();
      var totals = rows.stream().map(c -> Double.parseDouble(c[3])).sorted().toList();
      boolean within = bad == 0 && observed.equals(expected);
      passed &= within;
      PerfReport.line(
          String.format(
              "| %s | %d | %.0f | %.0f | %.0f | %.0f | %s |",
              step,
              rows.size(),
              nearestRank(totals, 0.50),
              nearestRank(totals, 0.95),
              nearestRank(totals, 0.99),
              totals.get(totals.size() - 1),
              within ? "통과" : "미달 (시간·상태 오류 " + bad + "건)"));
    }
    PerfReport.line(
        String.format(
            "- 미리보기 개별 시도 %d회, 429 %d회, 200 응답 p50 %.0fms, p95 %.0fms, p99 %.0fms, 최대 %.0fms. %s",
            PREVIEW_ATTEMPTS.size(),
            limited,
            attempts.isEmpty() ? Double.NaN : nearestRank(attempts, 0.50),
            attempts.isEmpty() ? Double.NaN : nearestRank(attempts, 0.95),
            attempts.isEmpty() ? Double.NaN : nearestRank(attempts, 0.99),
            attempts.isEmpty() ? Double.NaN : attempts.get(attempts.size() - 1),
            passed ? "통과" : "미달"));
    if (!passed) {
      failures++;
    }
  }

  private static boolean importStepWithinLimit(double milliseconds) {
    return Double.isFinite(milliseconds)
        && milliseconds > 0
        && milliseconds <= IMPORT_STEP_LIMIT_MS;
  }

  private static boolean baselinePreviewCapture() {
    return Boolean.parseBoolean(env("PERF_BASELINE_PREVIEW_CAPTURE", "false"));
  }

  private static Duration previewObservationTimeout() {
    return baselinePreviewCapture() ? Duration.ofSeconds(90) : HTTP_TIMEOUT;
  }

  private void previewUntilServed(
      String who, String url, Cookie cookie, long began, PreviewExpectation expected)
      throws Exception {
    var request = httpRequest(as(url, cookie), previewObservationTimeout());
    long firstStart = System.nanoTime();
    for (int attempt = 1; attempt <= 6; attempt++) {
      long start = System.nanoTime();
      HttpResponse<byte[]> result = null;
      try {
        result = importResponse(request);
      } finally {
        long finished = System.nanoTime();
        int status = result == null ? 0 : result.statusCode();
        PREVIEW_ATTEMPTS.add(
            String.join(
                ",",
                who,
                String.valueOf(attempt),
                String.valueOf(status),
                String.valueOf((start - began) / 1_000_000.0),
                String.valueOf((finished - start) / 1_000_000.0),
                result == null ? "" : result.headers().firstValue("Retry-After").orElse(""),
                traceId(result)));
        if (status != 429) {
          reportImportStep(who, "preview", request, result, firstStart, finished);
        }
      }
      int status = result.statusCode();
      if (status != 429) {
        verifyPreview(who, importJson(result), expected);
        return;
      }
      long retryAfter = Long.parseLong(result.headers().firstValue("Retry-After").orElse("10"));
      Thread.sleep(TimeUnit.SECONDS.toMillis(retryAfter));
    }
    throw new IllegalStateException(who + " 미리보기가 6번 연속 429로 끝났습니다.");
  }

  private static void require(MvcResult result, int status) throws Exception {
    if (result.getResponse().getStatus() != status) {
      throw new IllegalStateException(
          "응답 상태 "
              + result.getResponse().getStatus()
              + ": "
              + abbreviate(result.getResponse().getContentAsString()));
    }
  }

  private void recordImportMapping(
      Map<String, long[]> stages,
      String name,
      String who,
      Cookie cookie,
      JsonNode batch,
      String mapping,
      int inputRows,
      long officeId)
      throws Exception {
    long batchId = batch.path("batchId").longValue();
    long version = batch.path("version").longValue();
    if (batchId <= 0
        || !batch.path("version").isIntegralNumber()
        || batch.path("officeId").longValue() != officeId) {
      throw new IllegalStateException("CSV 업로드 응답에 배치·버전·사무소가 일치하지 않습니다.");
    }
    ThrowingRunnable suggestion =
        () -> {
          var request = as("/api/import-batches/" + batchId + "/mapping-suggestion", cookie);
          var body =
              recordImportStep(who, "mapping-suggestion", httpRequest(request, HTTP_TIMEOUT));
          if (!body.path("sourceColumns").isArray()
              || body.path("sourceColumns").isEmpty()
              || !body.path("suggestedMappings").isArray()
              || body.path("suggestedMappings").isEmpty()) {
            throw new IllegalStateException("CSV 매핑 제안에 원본 열 또는 추천 매핑이 누락됐습니다.");
          }
        };
    ThrowingRunnable confirmation =
        () -> {
          var request =
              AuthFlowSupport.withCsrf(
                  put("/api/import-batches/" + batchId + "/mapping")
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(mapping)
                      .header("If-Match", Long.toString(version))
                      .cookie(cookie));
          var body = recordImportStep(who, "confirm-mapping", httpRequest(request, HTTP_TIMEOUT));
          long mappedBatch = body.path("batchId").longValue();
          long mappedOffice = body.path("officeId").longValue();
          int mappedRows = body.path("rowCount").intValue();
          long mappedVersion = body.path("version").longValue();
          if (mappedBatch != batchId
              || mappedOffice != officeId
              || mappedRows != inputRows
              || mappedVersion <= version) {
            throw new IllegalStateException(
                "CSV 매핑 확정 불일치 "
                    + name
                    + " 예상/실제 배치 "
                    + batchId
                    + "/"
                    + mappedBatch
                    + ", 사무소 "
                    + officeId
                    + "/"
                    + mappedOffice
                    + ", 행수 "
                    + inputRows
                    + "/"
                    + mappedRows
                    + ", 이전/응답 버전 "
                    + version
                    + "/"
                    + mappedVersion);
          }
        };
    if (name.equals(who)) {
      suggestion.run();
      confirmation.run();
    } else {
      recordedStage(stages, name + ".mapping-suggestion", "", suggestion);
      recordedStage(stages, name + ".confirm-mapping", "", confirmation);
    }
  }

  private JsonNode recordImportStep(String who, String step, HttpRequest request) throws Exception {
    long start = System.nanoTime();
    HttpResponse<byte[]> result = null;
    try {
      result = importResponse(request);
    } finally {
      reportImportStep(who, step, request, result, start, System.nanoTime());
    }
    return importJson(result);
  }

  private static void reportImportStep(
      String who,
      String step,
      HttpRequest request,
      HttpResponse<byte[]> response,
      long start,
      long finish) {
    IMPORT_STEPS.add(
        String.join(
            ",",
            who,
            step,
            String.valueOf(response == null ? 0 : response.statusCode()),
            String.valueOf((finish - start) / 1_000_000.0),
            request.method(),
            request.uri().getPath(),
            traceId(response)));
  }

  private static String traceId(HttpResponse<byte[]> response) {
    return response == null
        ? ""
        : response.headers().firstValue(TraceIdFilter.RESPONSE_HEADER).orElse("");
  }

  private void recordedStage(
      Map<String, long[]> stages, String name, String note, ThrowingRunnable body)
      throws Exception {
    if (stages == null) {
      timedStage(name, note, body);
      return;
    }
    String label =
        IMPORT_ROWS > SpreadsheetParser.MAX_ROWS ? name : name.substring(name.indexOf('.') + 1);
    long start = System.nanoTime();
    long cpuStart = ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime();
    if (Boolean.parseBoolean(env("PERF_IMPORT_RECORDER", "false"))) {
      try {
        timedStage(name, note, body);
      } finally {
        stages.put(label, new long[] {start, System.nanoTime()});
      }
      return;
    }
    try {
      body.run();
    } finally {
      long end = System.nanoTime();
      stages.put(label, new long[] {start, end});
      long cpuMillis =
          (ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime() - cpuStart) / 1_000_000;
      PerfReport.line(
          "| "
              + name
              + " | "
              + (end - start) / 1_000_000
              + " | 격리 계측 없음 | 반입 스레드 CPU "
              + cpuMillis
              + "ms "
              + note
              + " |");
      if (end - start > IMPORT_EXPORT_LIMIT_SECONDS * 1_000_000_000L) {
        failures++;
        PerfReport.line("> `" + name + "` 기준 초과");
      }
      pgStatStatementsDump(label);
    }
  }

  private void pgStatStatementsDump(String label) {
    if (!Boolean.parseBoolean(env("PERF_PGSS", "false"))) {
      return;
    }
    try {
      StringBuilder out =
          new StringBuilder(
              "calls,total_ms,mean_ms,max_ms,rows,shared_hit,shared_read,temp_written_blks,"
                  + "wal_bytes,query\n");
      jdbc.query(
          "SELECT calls, total_exec_time, mean_exec_time, max_exec_time, rows,"
              + " shared_blks_hit, shared_blks_read, temp_blks_written, wal_bytes,"
              + " regexp_replace(left(query, 400), '\\s+', ' ', 'g') FROM pg_stat_statements"
              + " WHERE dbid = (SELECT oid FROM pg_database WHERE datname = current_database())"
              + " ORDER BY total_exec_time DESC LIMIT 40",
          rs -> {
            out.append(rs.getLong(1))
                .append(',')
                .append(String.format("%.1f", rs.getDouble(2)))
                .append(',')
                .append(String.format("%.2f", rs.getDouble(3)))
                .append(',')
                .append(String.format("%.1f", rs.getDouble(4)))
                .append(',')
                .append(rs.getLong(5))
                .append(',')
                .append(rs.getLong(6))
                .append(',')
                .append(rs.getLong(7))
                .append(',')
                .append(rs.getLong(8))
                .append(',')
                .append(rs.getLong(9))
                .append(",\"")
                .append(rs.getString(10).replace("\"", "'"))
                .append("\"\n");
          });
      PerfReport.write("pgss-" + label + ".csv", out.toString());
      jdbc.execute("SELECT pg_stat_statements_reset()");
    } catch (RuntimeException e) {
      PerfReport.line("- pg_stat_statements 수집 실패: " + e.getMessage());
    }
  }

  private void timedStage(String name, String note, ThrowingRunnable body) throws Exception {
    SqlRecorder.Scenario scenario = SqlRecorder.begin(name);
    long start = System.nanoTime();
    HeapSampler.Peak peak;
    try (HeapSampler sampler = new HeapSampler()) {
      try {
        body.run();
      } finally {
        peak = sampler.stop();
        SqlRecorder.end();
      }
    }
    long millis = (System.nanoTime() - start) / 1_000_000;
    PerfReport.line("| " + name + " | " + millis + " | " + peak.describe() + " | " + note + " |");
    if (millis > IMPORT_EXPORT_LIMIT_SECONDS * 1000 || peak.sampledUsedBytes() > HEAP_LIMIT_BYTES) {
      failures++;
      PerfReport.line("> `" + name + "` 기준 초과");
    }
    List<SqlRecorder.Stat> stats = scenario.byTotalTime();
    int rank = 0;
    for (SqlRecorder.Stat stat : stats) {
      if (rank >= 3 || stat.totalMillis() < 200) {
        break;
      }
      rank++;
      String file = name + "-" + rank + ".txt";
      String plan = "";
      if (SqlRecorder.explainable(stat.sql)) {
        List<String> lines = SqlRecorder.explain(dataSource, stat);
        plan = "\n\n" + String.join("\n", lines);
        PerfReport.plan(
            file,
            "-- 호출 "
                + stat.count
                + "회, 합계 "
                + String.format("%.0f", stat.totalMillis())
                + "ms\n"
                + stat.sql
                + plan);
        PerfReport.line(
            "> `"
                + name
                + "` SQL "
                + rank
                + ": "
                + stat.count
                + "회 합계 "
                + String.format("%.0f", stat.totalMillis())
                + "ms, 호출당 최대 "
                + String.format("%.1f", stat.maxMillis())
                + "ms, 실행계획 실행 "
                + PerfReport.executionMillis(lines)
                + "ms, 순차 스캔 "
                + PerfReport.seqScans(lines));
      } else {
        PerfReport.line(
            "> `"
                + name
                + "` SQL "
                + rank
                + ": "
                + stat.count
                + "회 합계 "
                + String.format("%.0f", stat.totalMillis())
                + "ms (쓰기 문장) "
                + abbreviateSql(stat.sql));
      }
    }
  }

  private static String abbreviateSql(String sql) {
    String text = sql.replaceAll("\\s+", " ");
    return "`" + (text.length() > 110 ? text.substring(0, 110) : text) + "`";
  }

  @Test
  @Order(5)
  void exportMigration() {
    guard(
        "exportMigration",
        () -> {
          PerfReport.section("데이터 내보내기");
          PerfReport.line("| 단계 | 시간(ms) | 힙 | 비고 |\n|---|---|---|---|");
          String body =
              "{\"scope\":\"TABLES\",\"tables\":[\"PROPERTY\",\"CUSTOMER\",\"CONTRACT\",\"FEE\",\"PAYMENT\",\"TASK\",\"VISIT\"]}";
          exportOnce("export-large-office", ownerLarge, body, fixture.largeOffice);
          exportOnce("export-mid-office", ownerMid, body, fixture.midOffice);
        });
  }

  private void exportOnce(String name, Cookie cookie, String body, long officeId) throws Exception {
    long[] id = new long[1];
    timedStage(
        name,
        "",
        () -> {
          MvcResult result =
              mockMvc
                  .perform(
                      AuthFlowSupport.withCsrf(
                          post("/api/exports")
                              .contentType(MediaType.APPLICATION_JSON)
                              .content(body)
                              .cookie(cookie)))
                  .andReturn();
          require(result, 201);
          id[0] = AuthFlowSupport.json(result).get("exportId").longValue();
        });
    Map<String, Object> job =
        jdbc.queryForMap("SELECT status, file_object_key FROM export_job WHERE id = ?", id[0]);
    String key = (String) job.get("file_object_key");
    long size =
        key == null ? -1 : objectStorage.find(key).map(bytes -> (long) bytes.length).orElse(-1L);
    PerfReport.line(
        "> `"
            + name
            + "` 사무소 "
            + officeId
            + " 결과: 상태 "
            + job.get("status")
            + ", 압축 파일 "
            + size / 1024
            + "KB");
  }

  @Test
  @Order(5)
  @EnabledIfEnvironmentVariable(named = "PERF_FINGERPRINT_FILE", matches = ".+")
  void legacyKeywordFingerprint() throws Exception {
    StringBuilder lines = new StringBuilder();
    String mergedName =
        jdbc.queryForObject(
            "SELECT m.name FROM customer_merge_log l JOIN customer m ON m.id ="
                + " l.merged_customer_id JOIN customer p ON p.id = l.primary_customer_id WHERE"
                + " p.office_id = ? AND m.office_id = p.office_id ORDER BY l.id LIMIT 1",
            String.class,
            fixture.largeOffice());
    List<String> keywords =
        List.of(
            "가상고객 12",
            "가상고객 123",
            "가상고객 1234",
            "가상고객 7",
            "가상고객 1",
            "가상고객 19999",
            "000-0001-0100",
            "123",
            "없는고객",
            mergedName);
    for (String keyword : keywords) {
      for (String sort : Arrays.asList(null, "updatedAt,desc", "name", "createdAt,desc")) {
        for (int page : List.of(0, 3, 40)) {
          MvcResult sliced =
              mockMvc
                  .perform(
                      post("/api/customers/slice")
                          .cookie(ownerLarge, xsrf())
                          .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
                          .contentType(MediaType.APPLICATION_JSON)
                          .content(
                              "{\"criteria\":{\"keyword\":\""
                                  + keyword
                                  + "\""
                                  + (sort == null ? "" : ",\"sort\":\"" + sort + "\"")
                                  + "},\"page\":"
                                  + page
                                  + ",\"size\":25}"))
                  .andReturn();
          lines.append(fingerprint("SLICE " + sort, keyword, page, sliced));
        }
      }
      for (int page : List.of(0, 3, 40)) {
        MvcResult listed =
            mockMvc
                .perform(
                    as("/api/customers", ownerLarge)
                        .param("keyword", keyword)
                        .param("page", Integer.toString(page))
                        .param("size", "25"))
                .andReturn();
        lines.append(fingerprint("GET", keyword, page, listed));
        MvcResult searched =
            mockMvc
                .perform(
                    post("/api/customers/search")
                        .cookie(ownerLarge, xsrf())
                        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            "{\"criteria\":{\"keyword\":\""
                                + keyword
                                + "\"},\"page\":"
                                + page
                                + ",\"size\":25}"))
                .andReturn();
        lines.append(fingerprint("POST", keyword, page, searched));
      }
    }
    java.nio.file.Files.writeString(
        java.nio.file.Path.of(System.getenv("PERF_FINGERPRINT_FILE")),
        lines.toString(),
        StandardCharsets.UTF_8);
  }

  private static String fingerprint(String method, String keyword, int page, MvcResult result)
      throws Exception {
    int status = result.getResponse().getStatus();
    if (status != 200) {
      return String.join("|", method, keyword, Integer.toString(page), Integer.toString(status))
          + "|-|-|-\n";
    }
    var body = AuthFlowSupport.json(result);
    StringBuilder ids = new StringBuilder();
    for (var item : body.get("items")) {
      ids.append(item.get("customerId").asLong()).append(',');
    }
    String total =
        body.has("totalElements")
            ? Long.toString(body.get("totalElements").asLong())
            : "next=" + body.get("hasNext").asBoolean();
    return String.join(
            "|",
            method,
            keyword,
            Integer.toString(page),
            Integer.toString(status),
            total,
            sha256(ids.toString()),
            sha256(body.get("items").toString()))
        + "\n";
  }

  private static String sha256(String value) throws Exception {
    return java.util.HexFormat.of()
        .formatHex(
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  @Order(6)
  void finish() {
    PerfReport.section("실패한 구간");
    PerfReport.line(failures == 0 ? "- 없음" : "- 실패 구간 " + failures + "개, 위 본문 참고");
    if ("true".equalsIgnoreCase(System.getenv("PERF_ENFORCE")) && failures > 0) {
      throw new AssertionError("성능 시험에 실패한 구간이 있다.");
    }
  }
}
