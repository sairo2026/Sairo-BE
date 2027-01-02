package com.sairo.be.domain.task.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(
    properties = {"sairo.work.handoff-enabled=true", "sairo.work.assigned-edit-only=true"})
class HandoverTransferIntegrationTest extends CustomerIntegrationTestBase {

  private static final String TRANSFER = "/api/work/handover/transfer";

  private TestData.Staff owner;
  private TestData.Staff from;
  private TestData.Staff to;
  private Cookie cookie;
  private long office;

  @BeforeEach
  void members() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    from = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    to = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    cookie = cookieOf(owner);
    office = owner.office().getId();
  }

  private long fromId() {
    return from.membership().getId();
  }

  private long toId() {
    return to.membership().getId();
  }

  private long task(String source, String status) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, status, source_type,"
            + " source_id, completed_at) VALUES (?, '전화', ?, current_date + 2, ?, ?, CASE WHEN ? ="
            + " 'MANUAL' THEN NULL ELSE 987654 END, CASE WHEN ? = 'DONE' THEN now() END) RETURNING"
            + " id",
        Long.class,
        office,
        fromId(),
        status,
        source,
        source,
        status);
  }

  private long contract(long property) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
            + " contract_status, seller_landlord_name, buyer_tenant_name) VALUES (?, ?, 'SALE', ?,"
            + " 'DRAFT', 'a', 'b') RETURNING id",
        Long.class,
        office,
        property,
        fromId());
  }

  private long visit(long customer) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
            + " period_start_date, period_end_date) VALUES (?, ?, ?, 'CONFIRMED', '2027-01-01',"
            + " '2027-01-20') RETURNING id",
        Long.class,
        office,
        customer,
        fromId());
  }

  private static String item(String type, long id, long version) {
    return "{\"targetType\":\"" + type + "\",\"targetId\":" + id + ",\"version\":" + version + "}";
  }

  private String body(String mode, String extra, String... items) {
    return "{\"fromMembershipId\":"
        + fromId()
        + ",\"toMembershipId\":"
        + toId()
        + ",\"mode\":\""
        + mode
        + "\""
        + extra
        + ",\"items\":["
        + String.join(",", items)
        + "]}";
  }

  private JsonNode ok(String url, String body) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(jsonPostAs(url, body, cookie)).andExpect(status().isOk()).andReturn());
  }

  private static Map<String, String> results(JsonNode response) {
    Map<String, String> results = new HashMap<>();
    response
        .get("items")
        .forEach(
            row ->
                results.put(
                    row.get("targetType").asString() + row.get("targetId").longValue(),
                    row.get("result").asString()));
    return results;
  }

  private long manager(String table, String column, long id) {
    return jdbcTemplate.queryForObject(
        "SELECT " + column + " FROM " + table + " WHERE id = ?", Long.class, id);
  }

  private static LocalDate today() {
    return LocalDate.now(ZoneId.of("Asia/Seoul"));
  }

  @Test
  void 미리보고_고른_항목만_넘기고_실패한_항목은_이유를_준다() throws Exception {
    long customer = insertCustomer(office, fromId(), "고객");
    long stale = insertCustomer(office, fromId(), "수정된 고객");
    long merged = insertCustomer(office, fromId(), "병합된 고객");
    mergeRow(customer, merged, fromId());
    long property = createProperty(cookie, "매물", categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE id = ?", fromId(), property);
    long manual = task("MANUAL", "TODO");
    long done = task("MANUAL", "DONE");
    long contract = contract(property);
    long visit = visit(customer);
    mockMvc
        .perform(authedGet("/api/work/handover/preview?fromMembershipId=" + fromId(), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.kinds[0].count").value(2))
        .andExpect(jsonPath("$.kinds[1].count").value(1))
        .andExpect(jsonPath("$.kinds[2].count").value(1))
        .andExpect(jsonPath("$.kinds[3].count").value(1))
        .andExpect(jsonPath("$.kinds[4].count").value(1))
        .andExpect(jsonPath("$.kinds[0].capped").value(false));
    for (String type : new String[] {"CUSTOMER", "PROPERTY", "TASK", "CONTRACT", "VISIT"}) {
      mockMvc
          .perform(
              authedGet(
                  "/api/work/handover/items?targetType=" + type + "&fromMembershipId=" + fromId(),
                  cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.items.length()").value("CUSTOMER".equals(type) ? 2 : 1))
          .andExpect(jsonPath("$.items[0].title").isNotEmpty())
          .andExpect(jsonPath("$.hasNext").value(false));
    }

    JsonNode response =
        ok(
            TRANSFER,
            body(
                "TRANSFER",
                "",
                item("CUSTOMER", customer, customerVersion(customer)),
                item("CUSTOMER", stale, customerVersion(stale) + 5),
                item("CUSTOMER", merged, customerVersion(merged)),
                item("PROPERTY", property, propertyVersion(property)),
                item("TASK", manual, 1),
                item("TASK", done, 1),
                item("TASK", 99999999, 1),
                item("CONTRACT", contract, 1),
                item("VISIT", visit, 1)));
    assertThat(response.get("moved").intValue()).isEqualTo(5);
    assertThat(response.get("failed").intValue()).isEqualTo(4);
    assertThat(response.get("delegationId").isNull()).isTrue();
    assertThat(results(response))
        .containsEntry("CUSTOMER" + customer, "MOVED")
        .containsEntry("CUSTOMER" + stale, "VERSION_CONFLICT")
        .containsEntry("CUSTOMER" + merged, "NOT_TRANSFERABLE")
        .containsEntry("PROPERTY" + property, "MOVED")
        .containsEntry("TASK" + manual, "MOVED")
        .containsEntry("TASK" + done, "CLOSED")
        .containsEntry("TASK99999999", "NOT_FOUND")
        .containsEntry("CONTRACT" + contract, "MOVED")
        .containsEntry("VISIT" + visit, "MOVED");
    assertThat(manager("customer", "managing_membership_id", customer)).isEqualTo(toId());
    assertThat(manager("customer", "managing_membership_id", stale)).isEqualTo(fromId());
    assertThat(manager("contract", "managing_membership_id", contract)).isEqualTo(toId());
    assertThat(manager("visit_coordination", "manager_membership_id", visit)).isEqualTo(toId());
    mockMvc
        .perform(authedGet("/api/work/history?targetType=VISIT&targetId=" + visit, cookieOf(from)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].action").value("HANDOVER"))
        .andExpect(jsonPath("$.items[0].toMembershipId").value(toId()))
        .andExpect(jsonPath("$.items[0].actorMembershipId").value(owner.membership().getId()));
  }

  @Test
  void 휴가_위임은_나눠_넘기고_돌려받을_때_그_사이_바뀐_항목은_둔다() throws Exception {
    long first = insertCustomer(office, fromId(), "고객 1");
    long second = insertCustomer(office, fromId(), "고객 2");
    String returnOn = ",\"returnOn\":\"" + today().plusDays(5) + "\"";
    JsonNode started =
        ok(TRANSFER, body("LEAVE", returnOn, item("CUSTOMER", first, customerVersion(first))));
    long delegation = started.get("delegationId").longValue();
    ok(
        TRANSFER,
        body(
            "LEAVE",
            ",\"delegationId\":" + delegation,
            item("CUSTOMER", second, customerVersion(second))));
    mockMvc
        .perform(authedGet("/api/work/handover/delegations", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].delegationId").value(delegation))
        .andExpect(jsonPath("$.items[0].total").value(2))
        .andExpect(jsonPath("$.items[0].remaining").value(2))
        .andExpect(jsonPath("$.items[0].due").value(false));
    jdbcTemplate.update(
        "UPDATE customer SET managing_membership_id = ? WHERE id = ?",
        owner.membership().getId(),
        second);

    String url = "/api/work/handover/delegations/" + delegation + "/return";
    JsonNode returned = ok(url, "");
    assertThat(returned.get("moved").intValue()).isEqualTo(1);
    assertThat(returned.get("remaining").intValue()).isZero();
    assertThat(returned.get("status").asString()).isEqualTo("RETURNED");
    assertThat(results(returned))
        .containsEntry("CUSTOMER" + first, "MOVED")
        .containsEntry("CUSTOMER" + second, "ASSIGNEE_CHANGED");
    assertThat(manager("customer", "managing_membership_id", first)).isEqualTo(fromId());
    assertThat(manager("customer", "managing_membership_id", second))
        .isEqualTo(owner.membership().getId());
    assertError(mockMvc.perform(jsonPostAs(url, "", cookie)), ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 대표만_넘기고_다른_사무소와_잘못된_입력을_막는다() throws Exception {
    long customer = insertCustomer(office, fromId(), "고객");
    String item = item("CUSTOMER", customer, customerVersion(customer));
    mockMvc
        .perform(jsonPostAs(TRANSFER, body("TRANSFER", "", item), cookieOf(from)))
        .andExpect(status().isForbidden());
    var other = newStaff(OfficeMembershipRole.OWNER);
    assertError(
        mockMvc.perform(jsonPostAs(TRANSFER, body("TRANSFER", "", item), cookieOf(other))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            authedGet("/api/work/handover/preview?fromMembershipId=" + fromId(), cookieOf(other))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertFieldError(
        mockMvc.perform(jsonPostAs(TRANSFER, body("LEAVE", "", item), cookie)),
        "returnOn",
        "REQUIRED");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(TRANSFER, body("LEAVE", ",\"returnOn\":\"" + today() + "\"", item), cookie)),
        "returnOn",
        "OUT_OF_RANGE");
    assertThat(manager("customer", "managing_membership_id", customer)).isEqualTo(fromId());
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM work_delegation", Long.class))
        .isZero();
  }

  private String leave() {
    return ",\"returnOn\":\"" + today().plusDays(5) + "\"";
  }

  @Test
  void 돌려받은_항목의_제목은_저장하지_않고_다시_부를_때마다_읽는다() throws Exception {
    long customer = insertCustomer(office, fromId(), "위임한 고객");
    long delegation =
        ok(TRANSFER, body("LEAVE", leave(), item("CUSTOMER", customer, customerVersion(customer))))
            .get("delegationId")
            .longValue();
    String url = "/api/work/handover/delegations/" + delegation + "/return";

    JsonNode first = keyed(url);
    assertThat(first.get("items").get(0).get("title").asString()).isEqualTo("위임한 고객");
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT row_to_json(r)::text FROM idempotency_record r", String.class))
        .isNotEmpty()
        .noneMatch(row -> row.contains("위임한 고객"));
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", customer);

    JsonNode again = keyed(url);
    assertThat(again.get("moved").intValue()).isEqualTo(1);
    assertThat(again.get("items").get(0).get("title").isNull()).isTrue();
  }

  private JsonNode keyed(String url) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(jsonPostAs(url, "", cookie).header("Idempotency-Key", "handover-return-key-1"))
            .andExpect(status().isOk())
            .andReturn());
  }

  private JsonNode giveBack(long delegation) throws Exception {
    return ok("/api/work/handover/delegations/" + delegation + "/return", "");
  }

  private void reassign(String type, long id, long to, long version) throws Exception {
    ok(
        "/api/work/reassign",
        "{\"toMembershipId\":" + to + ",\"items\":[" + item(type, id, version) + "]}");
  }

  @Test
  void 위임_뒤_정식으로_다시_배정되면_같은_사람에게_돌아와도_되돌리지_않는다() throws Exception {
    long customer = insertCustomer(office, fromId(), "고객");
    long contract = contract(createProperty(cookie, "매물", categoryIdOf("APARTMENT")));
    long visit = visit(insertCustomer(office, fromId(), "방문 고객"));
    long other = owner.membership().getId();
    long delegation =
        ok(
                TRANSFER,
                body(
                    "LEAVE",
                    leave(),
                    item("CUSTOMER", customer, customerVersion(customer)),
                    item("CONTRACT", contract, 1),
                    item("VISIT", visit, 1)))
            .get("delegationId")
            .longValue();
    reassign("CUSTOMER", customer, other, customerVersion(customer));
    reassign("CUSTOMER", customer, toId(), customerVersion(customer));
    for (long manager : new long[] {other, toId()}) {
      String body = "{\"managingMembershipId\":" + manager + "}";
      long version = manager("contract", "version", contract);
      mockMvc
          .perform(
              jsonPatchAs("/api/contracts/" + contract + "/draft", body, cookie, (int) version))
          .andExpect(status().isOk());
      long visitVersion = manager("visit_coordination", "version", visit);
      mockMvc
          .perform(
              jsonPatchAs(
                  "/api/visit-coordinations/" + visit + "/manager",
                  "{\"managerMembershipId\":" + manager + "}",
                  cookie,
                  (int) visitVersion))
          .andExpect(status().isOk());
    }

    JsonNode returned = giveBack(delegation);

    assertThat(results(returned))
        .containsEntry("CUSTOMER" + customer, "ASSIGNEE_CHANGED")
        .containsEntry("CONTRACT" + contract, "ASSIGNEE_CHANGED")
        .containsEntry("VISIT" + visit, "ASSIGNEE_CHANGED");
    assertThat(returned.get("status").asString()).isEqualTo("RETURNED");
    assertThat(manager("customer", "managing_membership_id", customer)).isEqualTo(toId());
    assertThat(manager("contract", "managing_membership_id", contract)).isEqualTo(toId());
    assertThat(manager("visit_coordination", "manager_membership_id", visit)).isEqualTo(toId());
  }

  @Test
  void 중개보조원의_방문은_위임했다가_그대로_돌려받는다() throws Exception {
    from = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long visit = visit(insertCustomer(office, owner.membership().getId(), "방문 고객"));
    long delegation =
        ok(TRANSFER, body("LEAVE", leave(), item("VISIT", visit, 1)))
            .get("delegationId")
            .longValue();
    assertThat(manager("visit_coordination", "manager_membership_id", visit)).isEqualTo(toId());

    assertThat(results(giveBack(delegation))).containsEntry("VISIT" + visit, "MOVED");

    assertThat(manager("visit_coordination", "manager_membership_id", visit)).isEqualTo(fromId());
  }

  @Test
  void 돌려받을_수_없는_종류는_위임할_때_거절하고_역할이_바뀐_위임은_닫지_않는다() throws Exception {
    long kept = insertCustomer(office, fromId(), "위임한 고객");
    long delegation =
        ok(TRANSFER, body("LEAVE", leave(), item("CUSTOMER", kept, customerVersion(kept))))
            .get("delegationId")
            .longValue();
    long refused = insertCustomer(office, fromId(), "남은 고객");
    jdbcTemplate.update("UPDATE office_membership SET role = 'DEPUTY' WHERE id = ?", fromId());

    JsonNode response =
        ok(TRANSFER, body("LEAVE", leave(), item("CUSTOMER", refused, customerVersion(refused))));
    assertThat(results(response)).containsEntry("CUSTOMER" + refused, "NOT_RETURNABLE");
    assertThat(response.get("items").get(0).get("title").asString()).isEqualTo("남은 고객");
    assertThat(response.get("delegationId").isNull()).isTrue();
    assertThat(manager("customer", "managing_membership_id", refused)).isEqualTo(fromId());
    assertError(
        mockMvc.perform(
            jsonPostAs("/api/work/handover/delegations/" + delegation + "/return", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
    assertThat(manager("work_delegation", "remaining_count", delegation)).isEqualTo(1);

    jdbcTemplate.update("UPDATE office_membership SET role = 'AGENT' WHERE id = ?", fromId());
    assertThat(results(giveBack(delegation))).containsEntry("CUSTOMER" + kept, "MOVED");
    assertThat(manager("customer", "managing_membership_id", kept)).isEqualTo(fromId());
  }

  private void mergeTakingManager(long primary, long merged) throws Exception {
    mockMvc
        .perform(
            jsonPostAs(
                    "/api/customers/merge",
                    "{\"primaryCustomerId\":"
                        + primary
                        + ",\"mergedCustomerId\":"
                        + merged
                        + ",\"conflictResolutionNote\":\"같은 사람\",\"mergedCustomerVersion\":"
                        + customerVersion(merged)
                        + ",\"fieldChoices\":{\"managingMembershipId\":\"MERGED\"}}",
                    cookie)
                .header("If-Match", String.valueOf(customerVersion(primary))))
        .andExpect(status().isOk());
  }

  @Test
  void 위임한_고객의_담당이_병합으로_바뀌면_돌려받기가_덮어쓰지_않는다() throws Exception {
    long customer = insertCustomer(office, fromId(), "고객");
    long delegation =
        ok(TRANSFER, body("LEAVE", leave(), item("CUSTOMER", customer, customerVersion(customer))))
            .get("delegationId")
            .longValue();
    long other = owner.membership().getId();
    mergeTakingManager(customer, insertCustomer(office, other, "대표가 맡은 고객"));
    mergeTakingManager(customer, insertCustomer(office, toId(), "다시 맡긴 고객"));
    assertThat(manager("customer", "managing_membership_id", customer)).isEqualTo(toId());

    JsonNode returned = giveBack(delegation);

    assertThat(results(returned)).containsEntry("CUSTOMER" + customer, "ASSIGNEE_CHANGED");
    assertThat(manager("customer", "managing_membership_id", customer)).isEqualTo(toId());
    assertThat(
            count(
                "SELECT count(*) FROM work_assignment_event WHERE action = 'ASSIGN' AND"
                    + " target_id = ?",
                customer))
        .isEqualTo(2);
  }

  @Test
  void 위임한_고객을_지워도_나머지는_돌아오고_위임이_끝난다() throws Exception {
    long gone = insertCustomer(office, fromId(), "지울 고객");
    long kept = insertCustomer(office, fromId(), "남는 고객");
    long delegation =
        ok(
                TRANSFER,
                body(
                    "LEAVE",
                    leave(),
                    item("CUSTOMER", gone, customerVersion(gone)),
                    item("CUSTOMER", kept, customerVersion(kept))))
            .get("delegationId")
            .longValue();
    mockMvc
        .perform(
            jsonPostAs(
                "/api/home/recent",
                "{\"targetType\":\"CUSTOMER\",\"targetId\":" + gone + "}",
                cookie))
        .andExpect(status().isNoContent());

    mockMvc
        .perform(
            deleteAs("/api/customers/" + gone, cookie)
                .header("If-Match", String.valueOf(customerVersion(gone))))
        .andExpect(status().isNoContent());

    assertThat(count("SELECT count(*) FROM customer WHERE id = ?", gone)).isZero();
    assertThat(count("SELECT count(*) FROM recent_record WHERE target_id = ?", gone)).isZero();
    JsonNode returned = giveBack(delegation);
    assertThat(results(returned))
        .containsEntry("CUSTOMER" + gone, "NOT_FOUND")
        .containsEntry("CUSTOMER" + kept, "MOVED");
    assertThat(returned.get("status").asString()).isEqualTo("RETURNED");
  }

  private long count(String sql, long id) {
    return jdbcTemplate.queryForObject(sql, Long.class, id);
  }
}
