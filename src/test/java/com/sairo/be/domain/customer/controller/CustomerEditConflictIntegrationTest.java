package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OverlappingRequests;
import jakarta.servlet.http.Cookie;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class CustomerEditConflictIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private TransactionTemplate transaction;

  private Cookie first;
  private Cookie second;
  private Cookie ownerElsewhere;
  private long customer;
  private long duplicate;

  @BeforeEach
  void twoPeopleInOneOffice() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    first = cookieOf(owner);
    ownerElsewhere = cookieOf(owner);
    second = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    long manager = owner.membership().getId();
    customer = createCustomer(first, "처음 이름", null, manager);
    duplicate = createCustomer(first, "중복 고객", null, manager);
  }

  private ResultActions overlapped(Callable<?> earlier, Callable<ResultActions> later)
      throws Exception {
    return OverlappingRequests.secondWaitsForFirst(transaction, jdbcTemplate, earlier, later);
  }

  private ResultActions rename(long id, String name, Cookie cookie) throws Exception {
    return mockMvc.perform(
        jsonPatchAs("/api/customers/" + id, "{\"name\":\"" + name + "\"}", cookie, 1));
  }

  private ResultActions merge(long primary, long merged, Cookie cookie) throws Exception {
    return mockMvc.perform(
        jsonPostAs(
                "/api/customers/merge",
                "{\"primaryCustomerId\":"
                    + primary
                    + ",\"mergedCustomerId\":"
                    + merged
                    + ",\"conflictResolutionNote\":\"중복 등록\",\"mergedCustomerVersion\":1}",
                cookie)
            .header("If-Match", "1"));
  }

  private ResultActions consult(long id, Cookie cookie) throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            "/api/customers/" + id + "/consultations",
            "{\"occurredAt\":\"2026-09-01T10:00:00+09:00\",\"content\":\"후속\","
                + "\"consultationType\":\"FOLLOWUP\"}",
            cookie));
  }

  private ResultActions addCondition(long id, Cookie cookie) throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            "/api/customers/" + id + "/demand-conditions",
            "{\"dealType\":\"MONTHLY\",\"rentMax\":500000}",
            cookie));
  }

  private ResultActions addInterest(long id, long property, Cookie cookie) throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            "/api/customers/" + id + "/property-interests",
            "{\"propertyId\":" + property + ",\"startDate\":\"2026-09-05\",\"note\":\"처음\"}",
            cookie));
  }

  private static long idOf(ResultActions created, String key) throws Exception {
    return AuthFlowSupport.json(created.andExpect(status().isCreated()).andReturn())
        .get(key)
        .longValue();
  }

  private String nameOf(long id) {
    return jdbcTemplate.queryForObject("SELECT name FROM customer WHERE id = ?", String.class, id);
  }

  private long rows(String table) {
    Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
    return count == null ? -1 : count;
  }

  @Test
  void 같은_고객을_두_사람이_고치면_나중_사람은_버전_충돌을_받고_먼저_저장한_값이_남는다() throws Exception {
    ResultActions later =
        overlapped(
            () -> rename(customer, "먼저 저장", first).andExpect(status().isOk()),
            () -> rename(customer, "나중 저장", second));

    assertError(later, ErrorCode.VERSION_CONFLICT).andExpect(jsonPath("$.currentVersion").value(2));
    assertThat(nameOf(customer)).isEqualTo("먼저 저장");
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void 고객을_고치는_사이에_병합하면_버전_충돌을_받고_병합되지_않는다(boolean editedIsKept) throws Exception {
    ResultActions later =
        overlapped(
            () -> rename(customer, "먼저 저장", first).andExpect(status().isOk()),
            () ->
                editedIsKept
                    ? merge(customer, duplicate, ownerElsewhere)
                    : merge(duplicate, customer, ownerElsewhere));

    assertError(later, ErrorCode.VERSION_CONFLICT).andExpect(jsonPath("$.currentVersion").value(2));
    assertThat(nameOf(customer)).isEqualTo("먼저 저장");
    assertThat(rows("customer_merge_log")).isZero();
  }

  @Test
  void 병합하는_사이에_합쳐지는_고객을_고치면_충돌을_받고_덮어쓰지_않는다() throws Exception {
    ResultActions later =
        overlapped(
            () -> merge(customer, duplicate, first).andExpect(status().isOk()),
            () -> rename(duplicate, "나중 저장", second));

    later.andExpect(status().isConflict());
    assertThat(nameOf(duplicate)).isEqualTo("중복 고객");
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void 두_사람이_같은_고객들을_병합하면_나중_사람은_충돌을_받고_한_번만_병합된다(boolean sameDirection) throws Exception {
    ResultActions later =
        overlapped(
            () -> merge(customer, duplicate, first).andExpect(status().isOk()),
            () ->
                sameDirection
                    ? merge(customer, duplicate, ownerElsewhere)
                    : merge(duplicate, customer, ownerElsewhere));

    assertError(later, ErrorCode.INVALID_TRANSITION);
    assertThat(rows("customer_merge_log")).isEqualTo(1);
  }

  @Test
  void 고객을_고치는_사이에_남긴_상담은_저장되고_고친_값도_남는다() throws Exception {
    overlapped(
            () -> rename(customer, "먼저 저장", first).andExpect(status().isOk()),
            () -> consult(customer, second))
        .andExpect(status().isCreated());

    assertThat(nameOf(customer)).isEqualTo("먼저 저장");
    assertThat(rows("customer_consultation")).isEqualTo(1);
  }

  @Test
  void 고객을_고치는_사이에_더한_희망_조건은_저장되고_고친_값도_남는다() throws Exception {
    overlapped(
            () -> rename(customer, "먼저 저장", first).andExpect(status().isOk()),
            () -> addCondition(customer, second))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.version").value(3));

    assertThat(nameOf(customer)).isEqualTo("먼저 저장");
    assertThat(customerVersion(customer)).isEqualTo(3);
  }

  @Test
  void 같은_희망_조건을_두_사람이_고치면_나중_사람은_버전_충돌을_받고_먼저_저장한_값이_남는다() throws Exception {
    long condition = idOf(addCondition(customer, first), "conditionId");
    String url = "/api/demand-conditions/" + condition;

    ResultActions later =
        overlapped(
            () ->
                mockMvc
                    .perform(jsonPatchAs(url, "{\"rentMax\":600000}", first, 2))
                    .andExpect(status().isOk()),
            () -> mockMvc.perform(jsonPatchAs(url, "{\"rentMax\":700000}", second, 2)));

    assertError(later, ErrorCode.VERSION_CONFLICT).andExpect(jsonPath("$.currentVersion").value(3));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT rent_max FROM customer_demand_condition WHERE id = ?",
                Long.class,
                condition))
        .isEqualTo(600_000L);
  }

  @Test
  void 같은_관심_매물을_두_사람이_고치면_나중_사람은_버전_충돌을_받고_먼저_저장한_값이_남는다() throws Exception {
    long property = createProperty(first, "관심 매물", categoryIdOf("APARTMENT"));
    long interest = idOf(addInterest(customer, property, first), "interestId");
    String url = "/api/customer-property-interests/" + interest;

    ResultActions later =
        overlapped(
            () ->
                mockMvc
                    .perform(jsonPatchAs(url, "{\"note\":\"먼저\"}", first, 2))
                    .andExpect(status().isOk()),
            () -> mockMvc.perform(jsonPatchAs(url, "{\"note\":\"나중\"}", second, 2)));

    assertError(later, ErrorCode.VERSION_CONFLICT).andExpect(jsonPath("$.currentVersion").value(3));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT note FROM customer_property_interest WHERE id = ?", String.class, interest))
        .isEqualTo("먼저");
  }

  @Test
  void 병합하는_사이에_합쳐지는_고객에_남긴_상담은_충돌을_받고_저장되지_않는다() throws Exception {
    ResultActions later =
        overlapped(
            () -> merge(customer, duplicate, first).andExpect(status().isOk()),
            () -> consult(duplicate, second));

    assertError(later, ErrorCode.VERSION_CONFLICT);
    assertThat(rows("customer_consultation")).isZero();
  }
}
