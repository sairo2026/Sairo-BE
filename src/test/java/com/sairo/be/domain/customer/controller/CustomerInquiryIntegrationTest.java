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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@IntegrationTest
class CustomerInquiryIntegrationTest extends CustomerIntegrationTestBase {

  private TestData.Staff owner;
  private Cookie cookie;
  private long customer;

  @BeforeEach
  void customer() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
    customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "고객");
  }

  private static String url(long customerId) {
    return "/api/customers/" + customerId + "/inquiries";
  }

  private long condition(long customerId) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'JEONSE')"
            + " RETURNING id",
        Long.class,
        customerId);
  }

  private long create(long customerId, String body) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs(url(customerId), body, cookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("inquiryId")
        .longValue();
  }

  @Test
  void 한_사람의_문의마다_상태를_따로_두고_바뀐_기록을_남긴다() throws Exception {
    long condition = condition(customer);
    long property = createProperty(cookie, "내놓은 집", categoryIdOf("APARTMENT"));
    long demand =
        create(
            customer,
            "{\"role\":\"DEMAND\",\"title\":\"역삼 전세\",\"demandConditionId\":" + condition + "}");
    long selling = create(customer, "{\"role\":\"OWNER\",\"propertyId\":" + property + "}");
    mockMvc
        .perform(
            jsonPatchAs(
                url(customer) + "/" + demand,
                "{\"status\":\"RECOMMENDED\",\"statusNote\":\"두 곳 안내\"}",
                cookie,
                1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("RECOMMENDED"))
        .andExpect(jsonPath("$.title").value("역삼 전세"))
        .andExpect(jsonPath("$.version").value(2));
    assertError(
            mockMvc.perform(
                jsonPatchAs(url(customer) + "/" + demand, "{\"status\":\"FAILED\"}", cookie, 1)),
            ErrorCode.VERSION_CONFLICT)
        .andExpect(jsonPath("$.currentVersion").value(2));
    mockMvc
        .perform(authedGet(url(customer), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(jsonPath("$.items[0].inquiryId").value(demand))
        .andExpect(jsonPath("$.items[0].dealType").value("JEONSE"))
        .andExpect(jsonPath("$.items[1].inquiryId").value(selling))
        .andExpect(jsonPath("$.items[1].status").value("INQUIRY"))
        .andExpect(jsonPath("$.items[1].propertyName").value("내놓은 집"));
    mockMvc
        .perform(authedGet(url(customer) + "/" + demand + "/history", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].fromStatus").value("INQUIRY"))
        .andExpect(jsonPath("$.items[0].toStatus").value("RECOMMENDED"));
  }

  @Test
  void 병합된_고객의_문의는_최종_고객에서_이어진다() throws Exception {
    long merged = insertCustomer(owner.office().getId(), owner.membership().getId(), "합친 고객");
    long inquiry = create(merged, "{\"role\":\"OCCUPANT\"}");
    mergeRow(customer, merged, owner.membership().getId());
    mockMvc
        .perform(authedGet(url(merged), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.customerId").value(customer))
        .andExpect(jsonPath("$.items[0].inquiryId").value(inquiry));
    mockMvc
        .perform(jsonPatchAs(url(customer) + "/" + inquiry, "{\"status\":\"ON_HOLD\"}", cookie, 1))
        .andExpect(status().isOk());
  }

  @Test
  void 다른_고객의_조건과_다른_사무소와_중개보조원을_막는다() throws Exception {
    long stranger = insertCustomer(owner.office().getId(), owner.membership().getId(), "다른 고객");
    long foreign = condition(stranger);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                url(customer),
                "{\"role\":\"DEMAND\",\"demandConditionId\":" + foreign + "}",
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                url(customer),
                "{\"role\":\"OWNER\",\"demandConditionId\":" + condition(customer) + "}",
                cookie)),
        "demandConditionId",
        "NOT_ALLOWED");
    long inquiry = create(customer, "{\"role\":\"DEMAND\"}");
    assertError(
        mockMvc.perform(
            jsonPatchAs(url(stranger) + "/" + inquiry, "{\"status\":\"FAILED\"}", cookie, 1)),
        ErrorCode.RESOURCE_NOT_FOUND);
    var other = newStaff(OfficeMembershipRole.OWNER);
    assertError(
        mockMvc.perform(authedGet(url(customer), cookieOf(other))), ErrorCode.RESOURCE_NOT_FOUND);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    mockMvc.perform(authedGet(url(customer), cookieOf(deputy))).andExpect(status().isForbidden());
  }

  @Test
  void 연락_가능_시간은_버전을_맞춰_저장한다() throws Exception {
    String hours = "/api/customers/" + customer + "/contact-hours";
    mockMvc
        .perform(authedGet(hours, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.windows.length()").value(0))
        .andExpect(jsonPath("$.version").value(0));
    String body =
        "{\"windows\":[{\"day\":\"MON\",\"from\":\"10:00\",\"to\":\"24:00\"}],"
            + "\"note\":\"문자 먼저\"}";
    mockMvc
        .perform(jsonPutAs(hours, body, cookie, null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.windows[0].to").value("24:00"))
        .andExpect(jsonPath("$.note").value("문자 먼저"))
        .andExpect(jsonPath("$.version").value(1));
    assertError(mockMvc.perform(jsonPutAs(hours, body, cookie, null)), ErrorCode.VERSION_CONFLICT);
    mockMvc
        .perform(jsonPutAs(hours, "{\"windows\":[]}", cookie, 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(2));
    assertFieldError(
        mockMvc.perform(
            jsonPutAs(
                hours,
                "{\"windows\":[{\"day\":\"MON\",\"from\":\"18:00\",\"to\":\"10:00\"}]}",
                cookie,
                2)),
        "windows",
        "OUT_OF_RANGE");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT version FROM customer_contact_hours WHERE customer_id = ?",
                Long.class,
                customer))
        .isEqualTo(2);
  }
}
