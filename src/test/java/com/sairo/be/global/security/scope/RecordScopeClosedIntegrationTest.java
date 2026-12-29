package com.sairo.be.global.security.scope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.RequestBuilder;

@IntegrationTest
class RecordScopeClosedIntegrationTest extends CustomerIntegrationTestBase {

  private static final long NONE = 999_999_999L;
  private static final Map<String, String> QUERIES =
      Map.of(
          "GET /api/calendar/days", "?from=2027-01-01&to=2027-01-31",
          "GET /api/calendar/items", "?from=2027-01-01&to=2027-01-31",
          "GET /api/home/calendar", "?date=2027-01-05",
          "GET /api/customers/duplicate-candidates", "?name=나루 고객&phone=01022222222",
          "GET /api/properties/duplicate-check", "?address=시험로 나루",
          "GET /api/work/lookup", "?targetType=CUSTOMER&ids={customerId}",
          "GET /api/work/history", "?targetType=CUSTOMER&targetId={customerId}",
          "GET /api/work/changes", "?targetType=CUSTOMER&targetId={customerId}");
  private static final Map<String, String> SEARCHES =
      Map.of(
          "/api/customers/slice", "{\"criteria\":{}}",
          "/api/customers/count", "{\"criteria\":{}}",
          "/api/customers/filter", "{\"criteria\":{}}",
          "/api/properties/slice", "{\"criteria\":{}}",
          "/api/properties/count", "{\"criteria\":{}}",
          "/api/tasks/slice", "{}");

  private TestData.Staff owner;
  private TestData.Staff mine;
  private Cookie cookie;
  private Map<String, Object> variables;

  @DynamicPropertySource
  static void closeScope(DynamicPropertyRegistry registry) {
    registry.add("sairo.record-scope.settings-enabled", () -> "false");
  }

  @BeforeEach
  void records() throws Exception {
    owner = newStaff(OfficeMembershipRole.OWNER);
    mine = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    cookie = cookieOf(mine);
    long office = owner.office().getId();
    long them = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    Cookie ownerCookie = cookieOf(owner);
    long customer = createCustomer(ownerCookie, "나루 고객", "010-2222-2222", them);
    long property = createProperty(ownerCookie, "나루 매물", categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ?, address = '시험로 나루' WHERE id = ?",
        them,
        property);
    linkOwnerOccupant(office, property, customer, "OWNER", "2026-01-01");
    long consultation = createConsultationRow(customer, them, "FOLLOWUP");
    variables = new HashMap<>();
    variables.put("customerId", customer);
    variables.put("propertyId", property);
    variables.put("consultationId", consultation);
    variables.put(
        "conditionId",
        id(
            "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'JEONSE')"
                + " RETURNING id",
            customer));
    variables.put(
        "taskId",
        id(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date,"
                + " related_customer_id, related_property_id) VALUES (?, '나루 업무', ?,"
                + " '2027-01-05', ?, ?) RETURNING id",
            office,
            them,
            customer,
            property));
    variables.put(
        "contractId",
        id(
            "INSERT INTO contract (office_id, property_id, managing_membership_id, deal_type,"
                + " contract_status, sale_price, seller_landlord_name, buyer_tenant_name,"
                + " signed_date, balance_due_date) VALUES (?, ?, ?, 'SALE', 'SIGNED', 500000000,"
                + " '나루 매도인', '매수인', '2027-01-03', '2027-01-20') RETURNING id",
            office,
            property,
            them));
    long coordination =
        id(
            "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id,"
                + " status, period_start_date, period_end_date) VALUES (?, ?, ?, 'COORDINATABLE',"
                + " '2027-01-01', '2027-01-20') RETURNING id",
            office,
            customer,
            them);
    jdbcTemplate.update(
        "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
            + " property_office_id, sort_order) VALUES (?, ?, ?, ?, 1)",
        coordination,
        office,
        property,
        office);
    variables.put("coordinationId", coordination);
    variables.put("yearMonth", "2027-01");
    jdbcTemplate.update(
        "INSERT INTO recent_record (membership_id, office_id, target_type, target_id, viewed_at)"
            + " VALUES (?, ?, 'CUSTOMER', ?, now()), (?, ?, 'PROPERTY', ?, now())",
        mine.membership().getId(),
        office,
        customer,
        mine.membership().getId(),
        office,
        property);
  }

  private long id(String sql, Object... args) {
    return jdbcTemplate.queryForObject(sql, Long.class, args);
  }

  private String filled(String template) {
    String path = template;
    for (var variable : variables.entrySet()) {
      path = path.replace("{" + variable.getKey() + "}", String.valueOf(variable.getValue()));
    }
    return path.replaceAll("\\{[^}]+}", String.valueOf(NONE));
  }

  private String answer(RequestBuilder request) throws Exception {
    var response = mockMvc.perform(request).andReturn().getResponse();
    String type = String.valueOf(response.getContentType());
    return response.getStatus()
        + " "
        + (type.contains("json")
            ? response
                .getContentAsString(StandardCharsets.UTF_8)
                .replaceAll("\"traceId\":\"[^\"]*\"", "")
                .replaceAll("\"(asOf|countedAt)\":\"[^\"T]*T[^\"]*\"", "\"$1\":\"\"")
            : type);
  }

  private Map<String, String> answers() throws Exception {
    Map<String, String> answers = new TreeMap<>();
    for (String route : RecordScopeRules.classified()) {
      if (route.startsWith("GET ")) {
        String path = filled(route.substring(4) + QUERIES.getOrDefault(route, ""));
        answers.put(route, answer(authedGet(path, cookie)));
      }
    }
    for (var search : SEARCHES.entrySet()) {
      answers.put(
          "POST " + search.getKey(),
          answer(jsonPostAs(search.getKey(), search.getValue(), cookie)));
    }
    return answers;
  }

  @Test
  void 스위치가_꺼져_있으면_좁힌_설정_행이_있어도_직원의_모든_조회가_그대로다() throws Exception {
    Map<String, String> before = answers();
    for (String route :
        List.of(
            "GET /api/customers",
            "GET /api/customers/{customerId}",
            "GET /api/customers/{customerId}/timeline",
            "GET /api/customers/duplicate-candidates",
            "GET /api/properties",
            "GET /api/properties/{propertyId}",
            "GET /api/properties/duplicate-check",
            "GET /api/tasks",
            "GET /api/tasks/{taskId}",
            "GET /api/contracts",
            "GET /api/contracts/{contractId}",
            "GET /api/calendar/items",
            "GET /api/home/overview",
            "GET /api/visit-coordinations/{coordinationId}",
            "POST /api/customers/slice",
            "POST /api/customers/filter",
            "POST /api/properties/slice")) {
      assertThat(before.get(route)).as(route).startsWith("200 ").contains("나루");
    }
    long office = owner.office().getId();
    long member = owner.membership().getId();
    jdbcTemplate.update(
        "INSERT INTO office_record_scope (office_id, staff_scope, changed_by_membership_id,"
            + " changed_at) VALUES (?, 'ASSIGNED_AND_SHARED', ?, now())",
        office,
        member);
    jdbcTemplate.update(
        "INSERT INTO office_record_scope_member (membership_id, office_id, staff_scope) VALUES"
            + " (?, ?, 'ASSIGNED_AND_SHARED')",
        mine.membership().getId(),
        office);

    Map<String, String> after = answers();

    assertThat(after).containsOnlyKeys(before.keySet());
    assertSoftly(
        softly ->
            before.forEach(
                (route, answer) ->
                    softly.assertThat(after.get(route)).as(route).isEqualTo(answer)));
  }
}
