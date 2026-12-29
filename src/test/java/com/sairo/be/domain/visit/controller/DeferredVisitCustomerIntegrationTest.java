package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ApproverIntegrationTestBase;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.visit.deferred-customer-enabled=true")
class DeferredVisitCustomerIntegrationTest extends ApproverIntegrationTestBase {

  private static final String BASE = "/api/visit-coordinations";

  private JsonNode open(Cookie cookie, long property, boolean explicitNull) throws Exception {
    String body =
        """
        {%s"candidatePropertyIds":[%d],"periodStartDate":"%s","periodEndDate":"%s"}
        """
            .formatted(
                explicitNull ? "\"customerId\":null," : "", property, today(), today().plusDays(5));
    return AuthFlowSupport.json(
        mockMvc
            .perform(jsonPostAs(BASE, body, cookie))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("TIME_COLLECTING"))
            .andReturn());
  }

  private ResultActions attach(Cookie cookie, long id, long customer, long version)
      throws Exception {
    return mockMvc.perform(
        jsonPostAs(BASE + "/" + id + "/customer", "{\"customerId\":" + customer + "}", cookie)
            .header("If-Match", version));
  }

  @ParameterizedTest
  @ValueSource(strings = {"OCCUPANT", "OWNER"})
  void 승인자_조건을_먼저_수집하고_고객_연결_뒤에만_고객_링크를_발급한다(String approverType) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long property = newProperty(cookie);
    long id = open(cookie, property, false).get("coordinationId").longValue();
    String path = BASE + "/" + id;
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer WHERE office_id = ?",
                Long.class,
                owner.office().getId()))
        .isZero();
    mockMvc
        .perform(authedGet(BASE, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.deferredCustomerEnabled").value(true))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].customerId").value(nullValue()))
        .andExpect(jsonPath("$.items[0].customerName").value(""));
    mockMvc
        .perform(authedGet(path, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.customerId").value(nullValue()))
        .andExpect(jsonPath("$.customerName").value(""));
    for (String suffix : List.of("/customer-link", "/customer-link/reissue")) {
      assertError(
          mockMvc.perform(jsonPostAs(path + suffix, "", cookie)), ErrorCode.INVALID_TRANSITION);
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM visit_customer_link WHERE coordination_id = ?",
                Long.class,
                id))
        .isZero();

    String approvalJson =
        approvalBody(null, today().plusDays(1), today().plusDays(30))
            .replace("OCCUPANT", approverType);
    long approval =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPostAs(approvalsUrl(property), approvalJson, cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("approvalId")
            .longValue();
    String token = issueApproverToken(cookie, property, approval);
    mockMvc
        .perform(jsonPutAs(conditionsUrl(token), conditionJson(false), null, null))
        .andExpect(status().isOk());
    long condition = activeConditionId(approval);
    assertThat(condition).isPositive();
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "연결예정");
    mockMvc
        .perform(authedGet(BASE + "?customerId=" + customer, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));
    long version = coordinationVersion(id);
    attach(cookie, id, customer, version)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.coordinationId").value(id))
        .andExpect(jsonPath("$.customerId").value(customer))
        .andExpect(jsonPath("$.version").value(version + 1));
    assertError(attach(cookie, id, customer, version), ErrorCode.VERSION_CONFLICT);
    assertError(attach(cookie, id, customer, version + 1), ErrorCode.INVALID_TRANSITION);
    mockMvc
        .perform(authedGet(BASE + "?customerId=" + customer, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1));
    mockMvc
        .perform(authedGet(path, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.customerId").value(customer))
        .andExpect(jsonPath("$.customerName").value("연결예정"));
    assertThat(issueToken(cookie, id)).isNotBlank();
    mockMvc
        .perform(jsonPostAs(path + "/customer-link/reissue", "", cookie))
        .andExpect(status().isOk());
    assertThat(activeConditionId(approval)).isEqualTo(condition);
  }

  @Test
  void 다른_사무소와_보관_고객과_담당하지_않는_보조원은_연결하지_못한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    Cookie cookie = cookieOf(owner);
    long id = open(cookie, newProperty(cookie), true).get("coordinationId").longValue();
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "보관");
    long foreign = insertCustomer(other.office().getId(), other.membership().getId(), "다른사무소");
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", customer);
    long version = coordinationVersion(id);
    assertError(attach(cookieOf(other), id, foreign, version), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(attach(cookie, id, foreign, version), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(attach(cookieOf(deputy), id, customer, version), ErrorCode.FORBIDDEN);
    assertError(attach(cookie, id, customer, version), ErrorCode.CUSTOMER_ARCHIVED);
    mockMvc
        .perform(
            jsonPostAs(BASE + "/" + id + "/customer", "{\"customerId\":" + customer + "}", cookie))
        .andExpect(status().isBadRequest());
    assertThat(coordinationVersion(id)).isEqualTo(version);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT customer_id FROM visit_coordination WHERE id = ?", Long.class, id))
        .isNull();
  }

  @Test
  void 미연결_조율은_일정_확정과_발송을_차단하고_취소한_뒤_복제할_수_있다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    JsonNode created = open(cookie, newProperty(cookie), false);
    long id = created.get("coordinationId").longValue();
    long candidate =
        created.get("candidateProperties").get(0).get("candidatePropertyId").longValue();
    String path = BASE + "/" + id;
    String contact =
        """
        {"recordKind":"PHONE_AGREED","contactParty":"%s","contactMethod":"PHONE",
        "visitStartsAt":"%sT11:30:00+09:00","outsideApprovedTime":false}
        """;
    for (String invalid : List.of("CUSTOMER", "BOTH")) {
      assertError(
          mockMvc.perform(
              jsonPostAs(
                  path + "/contact-records",
                  contact.formatted(invalid, today().plusDays(2)),
                  cookie)),
          ErrorCode.INVALID_TRANSITION);
    }
    mockMvc
        .perform(
            jsonPostAs(
                path + "/contact-records",
                contact.formatted("APPROVER", today().plusDays(2)),
                cookie))
        .andExpect(status().isCreated());
    String items =
        """
        {"items":[{"candidatePropertyId":%d,"sortOrder":1,"visitDurationMinutes":30,"travelDurationMinutes":0}]}
        """
            .formatted(candidate);
    mockMvc
        .perform(authedGet(path + "/schedule/conflicts", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.conflicts").isEmpty());
    assertError(
        mockMvc.perform(jsonPutAs(path + "/schedule", items, cookie, coordinationVersion(id))),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        mockMvc.perform(authedGet(path + "/confirmation-messages", cookie)),
        ErrorCode.INVALID_TRANSITION);
    mockMvc
        .perform(
            jsonPostAs(path + "/cancel", "{}", cookie).header("If-Match", coordinationVersion(id)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"))
        .andExpect(jsonPath("$.customerId").value(nullValue()));
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "취소건");
    assertError(
        attach(cookie, id, customer, coordinationVersion(id)), ErrorCode.INVALID_TRANSITION);
    String body =
        """
        {"periodStartDate":"%s","periodEndDate":"%s"}
        """
            .formatted(today(), today().plusDays(7));
    long copy =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPostAs(path + "/clone", body, cookie))
                    .andExpect(status().isOk())
                    .andReturn())
            .get("coordinationId")
            .longValue();
    assertThat(copy).isNotEqualTo(id);
    mockMvc
        .perform(authedGet(BASE + "/" + copy, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.customerId").value(nullValue()))
        .andExpect(jsonPath("$.status").value("TIME_COLLECTING"));
  }

  @Test
  void 연결_직전에_보관한_후보와_기간이_지난_조율은_거절한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long property = newProperty(cookie);
    long id = open(cookie, property, true).get("coordinationId").longValue();
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "기한초과");
    jdbcTemplate.update("UPDATE property SET deleted_at = now() WHERE id = ?", property);
    assertError(
        attach(cookie, id, customer, coordinationVersion(id)), ErrorCode.CANDIDATE_NOT_ALLOWED);
    jdbcTemplate.update(
        "UPDATE visit_coordination SET period_start_date = ?, period_end_date = ? WHERE id = ?",
        today().minusDays(3),
        today().minusDays(1),
        id);
    assertError(
        attach(cookie, id, customer, coordinationVersion(id)), ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void DB에서도_미연결_링크와_상태_변경_및_고객_교체를_거절한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = open(cookie, newProperty(cookie), true).get("coordinationId").longValue();
    assertThatThrownBy(() -> setCoordinationStatus(id, "COORDINATABLE"))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_visit_coordination_deferred_customer");
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "INSERT INTO"
                        + " visit_customer_link(coordination_id,token_hash,expires_at,retention_until)"
                        + " VALUES(?,repeat('b',64), now()+interval '1 hour', current_date+90)",
                    id))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("visit customer is required");
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "연결검증");
    attach(cookie, id, customer, coordinationVersion(id)).andExpect(status().isOk());
    long other = insertCustomer(owner.office().getId(), owner.membership().getId(), "교체검증");
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE visit_coordination SET customer_id = ? WHERE id = ?", other, id))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("visit customer cannot be replaced");
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE visit_coordination SET customer_id = NULL WHERE id = ?", id))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("visit customer cannot be replaced");
  }

  @Test
  void 두_탭에서_다른_고객을_동시에_선택해도_한_명만_연결한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = open(cookie, newProperty(cookie), false).get("coordinationId").longValue();
    long first = insertCustomer(owner.office().getId(), owner.membership().getId(), "첫번째");
    long second = insertCustomer(owner.office().getId(), owner.membership().getId(), "두번째");
    long version = coordinationVersion(id);
    var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var one =
          pool.submit(
              () -> {
                start.await();
                return attach(cookie, id, first, version).andReturn().getResponse().getStatus();
              });
      var two =
          pool.submit(
              () -> {
                start.await();
                return attach(cookie, id, second, version).andReturn().getResponse().getStatus();
              });
      start.countDown();
      int firstStatus = one.get(30, TimeUnit.SECONDS);
      assertThat(List.of(firstStatus, two.get(30, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(200, 409);
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT customer_id FROM visit_coordination WHERE id = ?", Long.class, id))
          .isEqualTo(firstStatus == 200 ? first : second);
      assertThat(coordinationVersion(id)).isEqualTo(version + 1);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void 고객이_없어도_상세에서_승인자가_연_시간대를_보여_준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long property = newProperty(cookie);
    long id = open(cookie, property, true).get("coordinationId").longValue();
    String path = BASE + "/" + id;
    long approval = registerApproval(cookie, property, null, 0, 30);
    jdbcTemplate.update(
        "UPDATE property_access_approval SET valid_from = now() - interval '1 day' WHERE id = ?",
        approval);
    mockMvc
        .perform(authedGet(path, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.candidateProperties[0].approvalId").value(approval))
        .andExpect(jsonPath("$.candidateProperties[0].approverRespondedAt").value(nullValue()))
        .andExpect(jsonPath("$.candidateProperties[0].approverTimeSlots").isEmpty());

    String token = issueApproverToken(cookie, property, approval);
    mockMvc
        .perform(jsonPutAs(conditionsUrl(token), conditionJson(false), null, null))
        .andExpect(status().isOk());

    JsonNode candidate =
        AuthFlowSupport.json(
                mockMvc.perform(authedGet(path, cookie)).andExpect(status().isOk()).andReturn())
            .get("candidateProperties")
            .get(0);
    assertThat(candidate.get("approverRespondedAt").isNull()).isFalse();
    assertThat(candidate.get("applicableSlots")).isEmpty();
    JsonNode slots = candidate.get("approverTimeSlots");
    JsonNode last = slots.get(slots.size() - 1);
    assertThat(last.get("startsAt").asString()).startsWith(today().plusDays(5) + "T09:00");
    assertThat(last.get("endsAt").asString()).startsWith(today().plusDays(5) + "T18:00");

    mockMvc
        .perform(jsonPostAs(path + "/cancel", "{}", cookie).header("If-Match", 1))
        .andExpect(status().isOk());
    mockMvc
        .perform(authedGet(path, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.candidateProperties[0].approverTimeSlots").isEmpty());
  }

  @Test
  void 미지정_조율이_있어도_홈과_캘린더와_매물_상세와_담당_변경이_동작한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long property = newProperty(cookie);
    long id = open(cookie, property, true).get("coordinationId").longValue();
    mockMvc
        .perform(authedGet("/api/home", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.activeCoordinationCount").value(1))
        .andExpect(jsonPath("$.coordinationStatusCounts[0].count").value(1))
        .andExpect(jsonPath("$.todayScheduledVisits").isEmpty())
        .andExpect(jsonPath("$.openTasks").isEmpty());
    mockMvc
        .perform(authedGet("/api/properties/" + property, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.activeCoordinations[0].coordinationId").value(id));
    mockMvc
        .perform(
            jsonPatchAs(
                BASE + "/" + id + "/manager",
                "{\"managerMembershipId\":" + agent.membership().getId() + "}",
                cookie,
                coordinationVersion(id)))
        .andExpect(status().isOk());
    mockMvc
        .perform(authedGet(BASE, cookieOf(agent)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].managerMembershipId").value(agent.membership().getId()))
        .andExpect(jsonPath("$.items[0].customerId").value(nullValue()));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task WHERE office_id = ?",
                Long.class,
                owner.office().getId()))
        .isZero();

    var other = newStaff(OfficeMembershipRole.OWNER);
    assertError(
        mockMvc.perform(authedGet(BASE + "/" + id, cookieOf(other))), ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(authedGet("/api/home", cookieOf(other)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.activeCoordinationCount").value(0));
  }
}
