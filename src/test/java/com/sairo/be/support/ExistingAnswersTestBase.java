package com.sairo.be.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

public abstract class ExistingAnswersTestBase extends CustomerIntegrationTestBase {

  protected static final JsonMapper MAPPER = JsonMapper.builder().build();
  private static final String ANSWERS = "/scope/existing-answers.json";
  private static final List<String> ADDED =
      List.of(
          "field GET /api/customers.body.items[].lastContactAt",
          "field GET /api/customers.body.items[].nextContactOn",
          "field GET /api/customers/{customerId}.body.lastContactAt",
          "field GET /api/customers/{customerId}.body.nextContactOn",
          "field GET /api/customers/{customerId}/consultations.body.items[].contactMethod",
          "field GET /api/offices/current.body.businessContactPhone",
          "field GET /api/offices/current.body.contactPhoneWithoutBusiness",
          "field GET /api/offices/current.body.contactSourceWithoutBusiness",
          "field GET /api/offices/current.body.customerContactPhone",
          "field GET /api/offices/current.body.customerContactSource",
          "field GET /api/tasks.body.items[].importance",
          "field POST /api/customers/search.body.items[].lastContactAt",
          "field POST /api/customers/search.body.items[].nextContactOn",
          "field POST /api/customers/slice.body.items[].lastContactAt",
          "field POST /api/customers/slice.body.items[].nextContactOn",
          "route GET /api/calendar/days",
          "route GET /api/calendar/items",
          "route GET /api/customers/{customerId}/contact-hours",
          "route GET /api/customers/{customerId}/inquiries",
          "route GET /api/customers/{customerId}/inquiries/{inquiryId}/history",
          "route GET /api/customers/{customerId}/timeline",
          "route GET /api/home/overview",
          "route GET /api/quick-records",
          "route GET /api/quick-records/customer-defaults",
          "route GET /api/tasks/{taskId}",
          "route GET /api/view-preferences",
          "route GET /api/view-preferences/{key}",
          "route GET /api/work/features",
          "route POST /api/customers/filter",
          "route POST /api/tasks/slice");
  private static final long NONE = 999_999_999L;
  private static final Set<String> MONTH_DAYS = Set.of("calendarDays", "monthDays");
  private static final Set<String> RECORDED_DURING_TEST =
      Set.of("approvedAt", "countedAt", "effectiveAt", "occurredAt");
  private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
  private static final Pattern INSTANT =
      Pattern.compile(
          "(\\d{4}-\\d{2}-\\d{2})(T\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d+)?)?(?:Z|[+-]\\d{2}:\\d{2}))");
  private static final Map<String, String> QUERIES =
      Map.ofEntries(
          Map.entry("GET /api/calendar/days", "?from={from}&to={to}"),
          Map.entry("GET /api/calendar/items", "?from={from}&to={to}"),
          Map.entry("GET /api/home/calendar", "?date={dueDate}"),
          Map.entry("GET /api/contracts/{contractId}/fees/preview", "?assetKind=OTHER"),
          Map.entry("GET /api/settlements/{yearMonth}/details", "?metric=customerCountNew"),
          Map.entry("GET /api/customers/duplicate-candidates", "?name=나루 고객&phone=01022222222"),
          Map.entry("GET /api/properties/duplicate-check", "?address=시험로 나루"),
          Map.entry("GET /api/work/lookup", "?targetType=CUSTOMER&ids={customerId}"),
          Map.entry("GET /api/work/history", "?targetType=CUSTOMER&targetId={customerId}"),
          Map.entry("GET /api/work/changes", "?targetType=CUSTOMER&targetId={customerId}"));
  private static final Map<String, String> SEARCHES =
      Map.of(
          "POST /api/customers/search", "{\"criteria\":{}}",
          "POST /api/customers/slice", "{\"criteria\":{}}",
          "POST /api/customers/count", "{\"criteria\":{}}",
          "POST /api/customers/filter", "{\"criteria\":{}}",
          "POST /api/properties/search", "{\"criteria\":{}}",
          "POST /api/properties/slice", "{\"criteria\":{}}",
          "POST /api/properties/count", "{\"criteria\":{}}",
          "POST /api/contracts/search", "{\"criteria\":{}}",
          "POST /api/tasks/slice", "{}");
  private static final List<String> READS =
      List.of(
          "/api/apply-grants/received",
          "/api/calendar/days",
          "/api/calendar/items",
          "/api/contracts",
          "/api/contracts/{contractId}",
          "/api/contracts/{contractId}/documents/{documentId}",
          "/api/contracts/{contractId}/fees",
          "/api/contracts/{contractId}/fees/preview",
          "/api/contracts/{contractId}/followup-tasks",
          "/api/contracts/{contractId}/payment-schedules",
          "/api/contracts/{contractId}/revisions",
          "/api/contracts/{contractId}/status-history",
          "/api/customer-consultations/{consultationId}/revisions",
          "/api/customers",
          "/api/customers/count-jobs/{jobId}",
          "/api/customers/duplicate-candidates",
          "/api/customers/{customerId}",
          "/api/customers/{customerId}/assistant-view",
          "/api/customers/{customerId}/consultations",
          "/api/customers/{customerId}/contact-hours",
          "/api/customers/{customerId}/inquiries",
          "/api/customers/{customerId}/inquiries/{inquiryId}/history",
          "/api/customers/{customerId}/timeline",
          "/api/demand-conditions/{conditionId}/candidate-properties",
          "/api/devices",
          "/api/exports",
          "/api/exports/allowed-tables",
          "/api/exports/{exportId}",
          "/api/home",
          "/api/home/calendar",
          "/api/home/overview",
          "/api/import-batches",
          "/api/import-batches/{batchId}",
          "/api/import-batches/{batchId}/failed-rows.csv",
          "/api/import-batches/{batchId}/mapping-suggestion",
          "/api/import-batches/{batchId}/preservation",
          "/api/import-batches/{batchId}/preview",
          "/api/import-batches/{batchId}/rows",
          "/api/import-permissions/me",
          "/api/notifications",
          "/api/offices/current",
          "/api/offices/current/expiry-notice-policy",
          "/api/offices/current/memberships",
          "/api/offices/current/owner-transfer",
          "/api/offices/current/subprocessing-consent",
          "/api/owner-transfers/{transferId}",
          "/api/properties",
          "/api/properties/count-jobs/{jobId}",
          "/api/properties/duplicate-check",
          "/api/properties/{propertyId}",
          "/api/properties/{propertyId}/access-approvals",
          "/api/properties/{propertyId}/access-approvals/{approvalId}/apply-grants",
          "/api/properties/{propertyId}/access-approvals/{approvalId}/approver-conditions",
          "/api/properties/{propertyId}/access-approvals/{approvalId}/approver-property-link",
          "/api/properties/{propertyId}/cross-office-requests",
          "/api/properties/{propertyId}/cross-office-schedules",
          "/api/properties/{propertyId}/offers",
          "/api/property-categories",
          "/api/property-categories/{categoryId}/fields",
          "/api/quick-records",
          "/api/quick-records/customer-defaults",
          "/api/settlements",
          "/api/settlements/{yearMonth}",
          "/api/settlements/{yearMonth}/details",
          "/api/settlements/{yearMonth}/export",
          "/api/settlements/{yearMonth}/export.xlsx",
          "/api/settlements/{yearMonth}/memo",
          "/api/tasks",
          "/api/tasks/open",
          "/api/tasks/{taskId}",
          "/api/view-preferences",
          "/api/view-preferences/{key}",
          "/api/visit-coordinations",
          "/api/visit-coordinations/{coordinationId}",
          "/api/visit-coordinations/{coordinationId}/confirmation-deliveries",
          "/api/visit-coordinations/{coordinationId}/confirmation-messages",
          "/api/visit-coordinations/{coordinationId}/contact-records",
          "/api/visit-coordinations/{coordinationId}/schedule/conflicts",
          "/api/visit-coordinations/{coordinationId}/visit-requests",
          "/api/visit-request-notices",
          "/api/visit-requests/{requestId}",
          "/api/visit-reviews/received",
          "/api/visit-schedule-items/{itemId}/assistant-notices",
          "/api/visit-schedule-items/{itemId}/result-history",
          "/api/visit-trust/me",
          "/api/work/changes",
          "/api/work/customers",
          "/api/work/features",
          "/api/work/history",
          "/api/work/lookup");

  @TestBean protected Clock clock;

  @Autowired
  @Qualifier("requestMappingHandlerMapping") private RequestMappingHandlerMapping mappings;

  protected TestData.Staff owner;
  protected TestData.Staff mine;
  protected TestData.Staff deputy;
  protected final Map<String, Object> variables = new HashMap<>();

  @Override
  protected Cookie cookieOf(TestData.Staff staff) {
    return sessions.cookie(
        sessions.createMemberSession(staff.principal(), clock.instant(), clock.instant()));
  }

  static Clock clock() {
    return Clock.fixed(Instant.now().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
  }

  @BeforeEach
  void existingRecords() throws Exception {
    owner = newStaff(OfficeMembershipRole.OWNER);
    mine = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff other = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long office = owner.office().getId();
    long me = mine.membership().getId();
    long them = other.membership().getId();
    jdbcTemplate.update(
        "INSERT INTO import_permission_event (office_id, membership_id, membership_version,"
            + " allowed, actor_membership_id) SELECT office_id, id, version, true, ? FROM"
            + " office_membership WHERE id = ?",
        owner.membership().getId(),
        me);
    Cookie cookie = cookieOf(owner);
    LocalDate today = today();
    long customer = createCustomer(cookie, "나루 고객", "010-2222-2222", them);
    long own = createCustomer(cookie, "가람 고객", "010-3333-3333", me);
    mergeRow(customer, insertCustomer(office, them, "합친 고객"), them);
    long property = createProperty(cookie, "나루 매물", categoryIdOf("APARTMENT"));
    long ownProperty = createProperty(cookie, "가람 매물", categoryIdOf("OFFICETEL"));
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ?, address = '시험로 나루' WHERE id = ?",
        them,
        property);
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE id = ?", me, ownProperty);
    insertOffer(property, "SALE", "AVAILABLE", 500_000_000L, null, null);
    linkOwnerOccupant(office, property, customer, "OWNER", today.minusDays(30).toString());
    long consultation = createConsultationRow(customer, them, "FOLLOWUP");
    long condition =
        id(
            "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'JEONSE')"
                + " RETURNING id",
            customer);
    long task = task("나루 업무", them, today.plusDays(6), customer, property);
    task("지난 업무", them, today.minusDays(2), customer, null);
    task("오늘 업무", me, today, own, ownProperty);
    task("보조원 업무", deputy.membership().getId(), today, null, null);
    long contract =
        id(
            "INSERT INTO contract (office_id, property_id, managing_membership_id, deal_type,"
                + " contract_status, sale_price, seller_landlord_name, buyer_tenant_name,"
                + " signed_date, balance_due_date) VALUES (?, ?, ?, 'SALE', 'SIGNED', 500000000,"
                + " '나루 매도인', '매수인', ?, ?) RETURNING id",
            office,
            property,
            them,
            today,
            today.plusDays(20));
    jdbcTemplate.update(
        "INSERT INTO contract_payment_schedule (contract_id, installment_type, scheduled_date,"
            + " scheduled_amount) VALUES (?, 'INTERIM', ?, 900), (?, 'BALANCE', ?, 900)",
        contract,
        today.plusDays(9),
        contract,
        today.plusDays(20));
    long coordination = visit(office, customer, them, property, today);
    visit(office, own, me, ownProperty, today);
    variables.put("customerId", customer);
    variables.put("propertyId", property);
    variables.put("consultationId", consultation);
    variables.put("conditionId", condition);
    variables.put("taskId", task);
    variables.put("contractId", contract);
    variables.put("coordinationId", coordination);
    variables.put(
        "itemId", id("SELECT id FROM visit_schedule_item WHERE coordination_id = ?", coordination));
    variables.put("categoryId", categoryIdOf("APARTMENT"));
    variables.put("yearMonth", today.toString().substring(0, 7));
    variables.put("dueDate", today.plusDays(6));
    variables.put("from", today);
    variables.put("to", today.plusDays(30));
    fixRecordedTimes();
  }

  private void fixRecordedTimes() {
    List<Map<String, Object>> columns =
        jdbcTemplate.queryForList(
            """
            SELECT c.table_name, c.column_name FROM information_schema.columns c
            JOIN information_schema.tables t
              ON t.table_schema = c.table_schema AND t.table_name = c.table_name
            WHERE c.table_schema = 'public' AND t.table_type = 'BASE TABLE'
              AND c.is_generated = 'NEVER' AND c.column_name IN ('created_at', 'updated_at')
              AND c.data_type LIKE 'timestamp%'
            ORDER BY c.table_name, c.column_name
            """);
    Timestamp start = Timestamp.from(TimeRules.startOfDisplayDay(today()));
    jdbcTemplate.execute(
        (ConnectionCallback<Void>)
            connection -> {
              try (Statement statement = connection.createStatement()) {
                statement.execute("SET session_replication_role = replica");
                for (Map<String, Object> column : columns) {
                  String table = column.get("table_name").toString();
                  String name = column.get("column_name").toString();
                  int offset =
                      Math.floorMod(table.hashCode(), 500) + (name.equals("updated_at") ? 1000 : 0);
                  try (PreparedStatement update =
                      connection.prepareStatement(
                          "UPDATE "
                              + table
                              + " x SET "
                              + name
                              + " = CAST(? AS timestamptz) + (? + n.position) * interval"
                              + " '1 millisecond' FROM (SELECT ctid AS place, row_number()"
                              + " OVER (ORDER BY ctid) AS position FROM "
                              + table
                              + ") n WHERE x.ctid = n.place AND x."
                              + name
                              + " IS NOT NULL")) {
                    update.setTimestamp(1, start);
                    update.setInt(2, offset);
                    update.executeUpdate();
                  }
                }
              } finally {
                try (Statement statement = connection.createStatement()) {
                  statement.execute("RESET session_replication_role");
                }
              }
              return null;
            });
  }

  protected LocalDate today() {
    return TimeRules.displayDate(clock.instant());
  }

  private long id(String sql, Object... args) {
    return jdbcTemplate.queryForObject(sql, Long.class, args);
  }

  private long task(String title, long assignee, LocalDate due, Long customer, Long property) {
    return id(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date,"
            + " related_customer_id, related_property_id) VALUES (?, ?, ?, ?, CAST(? AS bigint),"
            + " CAST(? AS bigint)) RETURNING id",
        owner.office().getId(),
        title,
        assignee,
        due,
        customer,
        property);
  }

  private long visit(long office, long customer, long manager, long property, LocalDate today) {
    long coordination =
        id(
            "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id,"
                + " status, period_start_date, period_end_date) VALUES (?, ?, ?, 'COORDINATABLE',"
                + " ?, ?) RETURNING id",
            office,
            customer,
            manager,
            today,
            today.plusDays(10));
    long candidate =
        id(
            "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
                + " property_office_id, sort_order) VALUES (?, ?, ?, ?, 1) RETURNING id",
            coordination,
            office,
            property,
            office);
    Timestamp start =
        Timestamp.from(OffsetDateTime.parse(today.plusDays(3) + "T11:00:00+09:00").toInstant());
    jdbcTemplate.update(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order) VALUES (?, ?, ?, ?, ?, 1)",
        coordination,
        office,
        candidate,
        start,
        Timestamp.from(start.toInstant().plus(30, ChronoUnit.MINUTES)));
    return coordination;
  }

  private String filled(String template) {
    String path = template;
    for (var variable : variables.entrySet()) {
      path = path.replace("{" + variable.getKey() + "}", String.valueOf(variable.getValue()));
    }
    return path.replaceAll("\\{[^}]+}", String.valueOf(NONE));
  }

  protected Map<String, JsonNode> answers(TestData.Staff staff, Collection<String> routes)
      throws Exception {
    Cookie cookie = cookieOf(staff);
    Map<String, JsonNode> answers = new TreeMap<>();
    for (String route : routes) {
      String path = route.substring(route.indexOf(' ') + 1);
      if (route.startsWith("GET ")) {
        answers.put(
            route, answer(authedGet(filled(path + QUERIES.getOrDefault(route, "")), cookie)));
      } else if (SEARCHES.containsKey(route)) {
        answers.put(route, answer(jsonPostAs(path, SEARCHES.get(route), cookie)));
      }
    }
    return answers;
  }

  private JsonNode answer(RequestBuilder request) throws Exception {
    MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
    String type = String.valueOf(response.getContentType());
    ObjectNode answer = MAPPER.createObjectNode().put("status", response.getStatus());
    if (type.contains("json")) {
      answer.set(
          "body", stable("", MAPPER.readTree(response.getContentAsString(StandardCharsets.UTF_8))));
    } else {
      answer.put("type", type);
      if (type.startsWith("text/")) {
        answer.put("text", stable(response.getContentAsString(StandardCharsets.UTF_8)));
      }
    }
    return answer;
  }

  private JsonNode stable(String name, JsonNode node) {
    if (node.isObject()) {
      ObjectNode sorted = MAPPER.createObjectNode();
      for (String field : new TreeSet<>(node.propertyNames())) {
        if (MONTH_DAYS.contains(field)) {
          sorted.put(field, "<days>");
        } else if ("traceId".equals(field)) {
          sorted.put(field, "<trace>");
        } else {
          sorted.set(field, stable(field, node.get(field)));
        }
      }
      return sorted;
    }
    if (node.isArray()) {
      ArrayNode items = MAPPER.createArrayNode();
      node.forEach(item -> items.add(stable("", item)));
      return items;
    }
    if (!node.isString()) {
      return node;
    }
    if (RECORDED_DURING_TEST.contains(name) && recordedDuringTest(node.asString())) {
      return MAPPER.getNodeFactory().stringNode("<recent>");
    }
    return MAPPER
        .getNodeFactory()
        .stringNode(name.toLowerCase().endsWith("cursor") ? "<cursor>" : stable(node.asString()));
  }

  private boolean recordedDuringTest(String value) {
    if (!INSTANT.matcher(value).matches()) {
      return false;
    }
    Instant recorded = OffsetDateTime.parse(value).toInstant();
    return recorded.isAfter(clock.instant().minusSeconds(1))
        && recorded.isBefore(Instant.now().plusSeconds(1));
  }

  private String stable(String value) {
    String text =
        INSTANT
            .matcher(value)
            .replaceAll(
                found ->
                    OffsetDateTime.parse(found.group()).toInstant().equals(clock.instant())
                        ? "<clock>"
                        : relative(found.group(1)) + found.group(2));
    text = DATE.matcher(text).replaceAll(found -> relative(found.group()));
    return text.replace(today().toString().substring(0, 7), "<month>")
        .replaceAll("11110-2026-\\d{5}", "<license>")
        .replaceAll("10000\\d{5}", "<business>");
  }

  private String relative(String date) {
    long days = ChronoUnit.DAYS.between(today(), LocalDate.parse(date));
    return Math.abs(days) > 400 ? date : "D" + (days < 0 ? "" : "+") + days;
  }

  protected Set<String> existingRoutes() {
    Set<String> known =
        mappings.getHandlerMethods().keySet().stream()
            .flatMap(
                info ->
                    info.getMethodsCondition().getMethods().stream()
                        .map(RequestMethod::asHttpMethod)
                        .map(HttpMethod::name)
                        .flatMap(
                            method ->
                                info.getPatternValues().stream().map(path -> method + " " + path)))
            .collect(Collectors.toSet());
    Set<String> routes = new TreeSet<>(SEARCHES.keySet());
    READS.forEach(path -> routes.add("GET " + path));
    routes.retainAll(known);
    return routes;
  }

  protected Map<String, JsonNode> everyAnswer() throws Exception {
    Map<String, JsonNode> all = new TreeMap<>();
    for (TestData.Staff staff : List.of(owner, mine, deputy)) {
      answers(staff, existingRoutes())
          .forEach((route, answer) -> all.put(staff.membership().getRole() + " " + route, answer));
    }
    return all;
  }

  protected void assertExistingAnswers() throws Exception {
    JsonNode expected = MAPPER.readTree(resource(ANSWERS));
    Map<String, JsonNode> actual = everyAnswer();
    List<String> differences = new ArrayList<>();
    Set<String> added = new TreeSet<>();
    for (String route : expected.propertyNames()) {
      if (actual.containsKey(route)) {
        compare(route, expected.get(route), actual.get(route), differences, added);
      } else {
        differences.add(route + " 없음");
      }
    }
    Set<String> known =
        expected.propertyNames().stream()
            .map(ExistingAnswersTestBase::withoutRole)
            .collect(Collectors.toSet());
    existingRoutes().stream()
        .filter(route -> !known.contains(route))
        .forEach(route -> added.add("route " + route));
    assertThat(expected.size()).isGreaterThan(100);
    assertThat(differences).isEmpty();
    assertThat(added).containsExactlyInAnyOrderElementsOf(ADDED);
    for (TestData.Staff staff : List.of(owner, mine)) {
      assertMonthDays(staff, "/api/home", "calendarDays", today(), 1, 2, 1, 2);
      assertMonthDays(
          staff,
          "/api/home/calendar?date=" + today().plusDays(6),
          "monthDays",
          today().plusDays(6),
          1,
          2,
          1,
          2);
    }
    assertMonthDays(deputy, "/api/home", "calendarDays", today(), 0, 1, 0, 0);
    assertMonthDays(deputy, "/api/home/calendar?date=" + today(), "monthDays", today(), 0, 1, 0, 0);
  }

  private void assertMonthDays(
      TestData.Staff staff,
      String path,
      String field,
      LocalDate month,
      int pastTasks,
      int todayTasks,
      int laterTasks,
      int visits)
      throws Exception {
    List<String> expected = new ArrayList<>();
    addDay(expected, month, -2, pastTasks, 0);
    addDay(expected, month, 0, todayTasks, 0);
    addDay(expected, month, 3, 0, visits);
    addDay(expected, month, 6, laterTasks, 0);
    JsonNode body =
        MAPPER.readTree(
            mockMvc
                .perform(authedGet(path, cookieOf(staff)))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
    assertThat(
            body.get(field)
                .valueStream()
                .map(
                    day ->
                        day.get("date").asString()
                            + " "
                            + day.get("taskCount")
                            + " "
                            + day.get("visitCount")))
        .containsExactlyElementsOf(expected);
  }

  private static String resource(String name) throws IOException {
    try (InputStream file = ExistingAnswersTestBase.class.getResourceAsStream(name)) {
      assertThat(file).as(name).isNotNull();
      return new String(file.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static String withoutRole(String path) {
    return path.substring(path.indexOf(' ') + 1);
  }

  private void addDay(List<String> days, LocalDate month, int offset, int tasks, int visits) {
    LocalDate date = today().plusDays(offset);
    if (YearMonth.from(date).equals(YearMonth.from(month)) && tasks + visits > 0) {
      days.add(date + " " + tasks + " " + visits);
    }
  }

  private static void compare(
      String path,
      JsonNode expected,
      JsonNode actual,
      List<String> differences,
      Set<String> added) {
    if (expected.isObject() && actual.isObject()) {
      for (String field : expected.propertyNames()) {
        if (actual.has(field)) {
          compare(path + "." + field, expected.get(field), actual.get(field), differences, added);
        } else {
          differences.add(path + "." + field + " 없음");
        }
      }
      for (String field : actual.propertyNames()) {
        if (!expected.has(field)) {
          added.add("field " + withoutRole(path + "." + field).replaceAll("\\[\\d+]", "[]"));
        }
      }
    } else if (expected.isArray() && actual.isArray() && expected.size() == actual.size()) {
      for (int i = 0; i < expected.size(); i++) {
        compare(path + "[" + i + "]", expected.get(i), actual.get(i), differences, added);
      }
    } else if (!expected.toString().equals(actual.toString())) {
      differences.add(path + " " + expected + " -> " + actual);
    }
  }
}
