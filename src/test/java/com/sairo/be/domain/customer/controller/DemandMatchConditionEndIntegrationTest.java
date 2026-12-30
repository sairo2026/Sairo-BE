package com.sairo.be.domain.customer.controller;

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
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.demand-condition-end-enabled=true")
class DemandMatchConditionEndIntegrationTest extends CustomerIntegrationTestBase {

  private TestData.Staff owner;
  private Cookie cookie;
  private long customer;
  private long condition;
  private long property;
  private String url;

  @BeforeEach
  void setUp() throws Exception {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
    customer = createCustomer(cookie, "희망 고객", null, owner.membership().getId());
    condition = condition(customer);
    property = createProperty(cookie, "맞는 매물", categoryIdOf("OFFICETEL"));
    jdbcTemplate.update(
        "UPDATE property SET address = '서울 마포구 1', managing_membership_id = ?,"
            + " registration_stage = 'ACTIVE' WHERE id = ?",
        owner.membership().getId(),
        property);
    insertOffer(property, "MONTHLY", "AVAILABLE", null, 20_000_000L, 900_000L);
    url = "/api/demand-conditions/" + condition;
  }

  private long condition(long customerId) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/customers/" + customerId + "/demand-conditions",
                        "{\"dealType\":\"MONTHLY\",\"rentMax\":1000000}",
                        cookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("conditionId")
        .longValue();
  }

  private ResultActions end(String reason, long version, Cookie by) throws Exception {
    return mockMvc.perform(
        jsonPostAs(url + "/end", "{\"reason\":\"" + reason + "\"}", by)
            .header(HttpHeaders.IF_MATCH, version));
  }

  private ResultActions reopen(long version, Cookie by) throws Exception {
    return mockMvc.perform(
        jsonPostAs(url + "/reopen", "{}", by).header(HttpHeaders.IF_MATCH, version));
  }

  private ResultActions remove(long version, Cookie by) throws Exception {
    return mockMvc.perform(deleteAs(url, by).header(HttpHeaders.IF_MATCH, version));
  }

  private JsonNode get(String path) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(authedGet(path, cookie)).andExpect(status().isOk()).andReturn());
  }

  private void assertRecommended(boolean expected) throws Exception {
    int count = expected ? 1 : 0;
    assertThat(get(url + "/matching-properties").get("items").size()).isEqualTo(count);
    assertThat(get(url + "/candidate-properties").get("items").size()).isEqualTo(count);
    assertThat(get("/api/properties/" + property + "/matching-customers").get("items").size())
        .isEqualTo(count);
  }

  private List<String> roles() throws Exception {
    List<String> roles = new ArrayList<>();
    get("/api/customers/" + customer).get("roles").forEach(role -> roles.add(role.asString()));
    return roles;
  }

  private String stored() {
    return jdbcTemplate.queryForObject(
        "SELECT concat_ws('|', ended_at, end_reason, deleted_at) FROM customer_demand_condition"
            + " WHERE id = ?",
        String.class,
        condition);
  }

  @Test
  void 끝낸_조건은_고객_상세에_남고_양방향_추천에서_빠지며_다시_열면_돌아온다() throws Exception {
    assertRecommended(true);
    long version = customerVersion(customer);
    end("CONTRACTED", version, cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.endReason").value("CONTRACTED"))
        .andExpect(jsonPath("$.endedAt").isNotEmpty())
        .andExpect(jsonPath("$.version").value(version + 1));
    assertRecommended(false);
    JsonNode shown = get("/api/customers/" + customer).get("demandConditions");
    assertThat(shown.size()).isEqualTo(1);
    assertThat(shown.get(0).get("endReason").asString()).isEqualTo("CONTRACTED");
    assertThat(shown.get(0).path("endSupported").asBoolean()).isTrue();
    assertThat(roles()).contains("DEMAND");

    mockMvc
        .perform(jsonPatchAs(url, "{\"rentMax\":1100000}", cookie, version + 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.endReason").value("CONTRACTED"));
    assertRecommended(false);

    reopen(version + 2, cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.endReason").isEmpty())
        .andExpect(jsonPath("$.endedAt").isEmpty())
        .andExpect(jsonPath("$.version").value(version + 3));
    assertRecommended(true);
  }

  @Test
  void 삭제한_조건은_어디에도_나오지_않고_역할도_빠지지만_행과_지역은_남는다() throws Exception {
    jdbcTemplate.update(
        "INSERT INTO customer_demand_region (demand_condition_id, region_name) VALUES (?, '마포구')",
        condition);
    assertThat(roles()).contains("DEMAND");
    long version = customerVersion(customer);
    remove(version, cookie).andExpect(status().isNoContent());
    assertThat(customerVersion(customer)).isEqualTo(version + 1);

    JsonNode detail = get("/api/customers/" + customer);
    assertThat(detail.get("demandConditions").size()).isZero();
    assertThat(roles()).containsExactly("OTHER");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT has_role_relation FROM customer WHERE id = ?", Boolean.class, customer))
        .isFalse();
    assertThat(get("/api/customers?role=DEMAND").get("items").size()).isZero();
    assertThat(get("/api/customers?role=OTHER").get("items").size()).isEqualTo(1);
    assertThat(get("/api/properties/" + property + "/matching-customers").get("items").size())
        .isZero();
    for (String path : List.of("/matching-properties", "/candidate-properties")) {
      assertError(mockMvc.perform(authedGet(url + path, cookie)), ErrorCode.RESOURCE_NOT_FOUND);
    }
    assertError(
        mockMvc.perform(jsonPatchAs(url, "{\"rentMax\":1}", cookie, version + 1)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(end("FAILED", version + 1, cookie), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(reopen(version + 1, cookie), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer_demand_region WHERE demand_condition_id = ?",
                Long.class,
                condition))
        .isEqualTo(1L);
  }

  @Test
  void 남은_조건이_있으면_하나를_삭제해도_수요_역할을_지킨다() throws Exception {
    condition(customer);
    remove(customerVersion(customer), cookie).andExpect(status().isNoContent());
    assertThat(roles()).contains("DEMAND");
    assertThat(get("/api/customers?role=DEMAND").get("items").size()).isEqualTo(1);
  }

  @Test
  void 조건을_삭제한_뒤_소유_관계가_생겼다_사라져도_역할_표시와_필터가_같다() throws Exception {
    remove(customerVersion(customer), cookie).andExpect(status().isNoContent());
    jdbcTemplate.update(
        "INSERT INTO property_owner_occupant (office_id, property_id, customer_id, role,"
            + " start_date) VALUES (?, ?, ?, 'OWNER', current_date)",
        owner.office().getId(),
        property,
        customer);
    assertThat(get("/api/customers?role=OTHER").get("items").size()).isZero();
    jdbcTemplate.update("DELETE FROM property_owner_occupant WHERE customer_id = ?", customer);
    assertThat(roles()).containsExactly("OTHER");
    assertThat(get("/api/customers?role=OTHER").get("items").size()).isEqualTo(1);
  }

  @Test
  void 응답을_못_받아_다시_보내면_예전_버전이어도_성공하고_아무것도_바꾸지_않는다() throws Exception {
    long version = customerVersion(customer);
    reopen(version - 1, cookie).andExpect(status().isOk());
    assertThat(customerVersion(customer)).isEqualTo(version);

    end("FAILED", version, cookie).andExpect(status().isOk());
    String ended = stored();
    end("FAILED", version, cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(version + 1));
    assertThat(stored()).isEqualTo(ended);
    assertThat(customerVersion(customer)).isEqualTo(version + 1);

    assertError(end("OTHER", version, cookie), ErrorCode.VERSION_CONFLICT);
    String endedAt =
        get("/api/customers/" + customer).get("demandConditions").get(0).get("endedAt").asString();
    end("OTHER", version + 1, cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.endReason").value("OTHER"))
        .andExpect(jsonPath("$.endedAt").value(endedAt));

    remove(version + 2, cookie).andExpect(status().isNoContent());
    String deleted = stored();
    remove(version, cookie).andExpect(status().isNoContent());
    assertThat(stored()).isEqualTo(deleted);
    assertThat(customerVersion(customer)).isEqualTo(version + 3);
  }

  @Test
  void 버전_이유_권한_보관을_검사하고_거절하면_그대로_둔다() throws Exception {
    long version = customerVersion(customer);
    String before = stored();
    assertError(end("FAILED", version - 1, cookie), ErrorCode.VERSION_CONFLICT);
    assertError(remove(version - 1, cookie), ErrorCode.VERSION_CONFLICT);
    assertFieldError(end("UNKNOWN", version, cookie), "reason", "NOT_ALLOWED");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(url + "/end", "{}", cookie).header(HttpHeaders.IF_MATCH, version)),
        "reason",
        "REQUIRED");

    Cookie deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));
    assertError(end("FAILED", version, deputy), ErrorCode.FORBIDDEN);
    assertError(reopen(version, deputy), ErrorCode.FORBIDDEN);
    assertError(remove(version, deputy), ErrorCode.FORBIDDEN);
    Cookie foreign = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    assertError(end("FAILED", version, foreign), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(reopen(version, foreign), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(remove(version, foreign), ErrorCode.RESOURCE_NOT_FOUND);

    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", customer);
    assertError(end("FAILED", version, cookie), ErrorCode.CUSTOMER_ARCHIVED);
    assertError(remove(version, cookie), ErrorCode.CUSTOMER_ARCHIVED);
    assertThat(stored()).isEqualTo(before);
    assertThat(customerVersion(customer)).isEqualTo(version);
  }

  @Test
  void 병합된_고객의_조건도_대표_고객_버전으로_끝내고_삭제한다() throws Exception {
    long primary = createCustomer(cookie, "대표 고객", null, owner.membership().getId());
    mergeRow(primary, customer, owner.membership().getId());
    long version = customerVersion(primary);
    end("CONTRACTED", version, cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(version + 1));
    assertRecommended(false);
    remove(version + 1, cookie).andExpect(status().isNoContent());
    assertThat(get("/api/customers/" + primary).get("demandConditions").size()).isZero();
  }
}
