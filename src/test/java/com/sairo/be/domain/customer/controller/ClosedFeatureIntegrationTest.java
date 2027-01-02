package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@IntegrationTest
class ClosedFeatureIntegrationTest extends CustomerIntegrationTestBase {

  private TestData.Staff owner;
  private Cookie cookie;

  @DynamicPropertySource
  static void closeFeatures(DynamicPropertyRegistry registry) {
    registry.add("sairo.customer.inquiry-enabled", () -> "false");
    registry.add("sairo.quick-record.unclassified-property-enabled", () -> "false");
  }

  @BeforeEach
  void member() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
  }

  @Test
  void 문의가_닫혀_있으면_남은_문의가_있어도_모든_주소가_막히고_고객은_그대로_쓴다() throws Exception {
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long customer = createCustomer(cookie, "기존 고객", "010-1111-2222", member);
    long left = insertCustomer(office, member, "문의가 남은 고객");
    long inquiry =
        jdbcTemplate.queryForObject(
            "INSERT INTO customer_inquiry (office_id, customer_id, role, status, status_changed_at,"
                + " created_by_membership_id, created_at, updated_at) VALUES (?, ?, 'DEMAND',"
                + " 'INQUIRY', now(), ?, now(), now()) RETURNING id",
            Long.class,
            office,
            left,
            member);
    String url = "/api/customers/" + left;
    var before = jdbcTemplate.queryForList("SELECT * FROM customer_inquiry");
    mockMvc
        .perform(authedGet("/api/work/features", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.inquiryStatus").value(false))
        .andExpect(jsonPath("$.unclassifiedProperty").value(false))
        .andExpect(jsonPath("$.quickRecords").value(true));
    for (MockHttpServletRequestBuilder request :
        List.of(
            authedGet(url + "/inquiries", cookie),
            authedGet(url + "/inquiries/" + inquiry + "/history", cookie),
            authedGet(url + "/contact-hours", cookie),
            onceAs(url + "/inquiries", "{\"role\":\"DEMAND\"}", cookie),
            jsonPatchAs(url + "/inquiries/" + inquiry, "{\"status\":\"FAILED\"}", cookie, 1),
            jsonPutAs(url + "/contact-hours", "{\"windows\":[]}", cookie, null))) {
      assertError(mockMvc.perform(request), ErrorCode.FEATURE_NOT_OPEN);
    }
    assertThat(jdbcTemplate.queryForList("SELECT * FROM customer_inquiry")).isEqualTo(before);
    assertThat(
            jdbcTemplate.queryForObject("SELECT count(*) FROM customer_contact_hours", Long.class))
        .isZero();

    String existing = "/api/customers/" + customer;
    mockMvc
        .perform(authedGet(existing, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("기존 고객"));
    mockMvc.perform(authedGet(existing + "/timeline", cookie)).andExpect(status().isOk());
    mockMvc
        .perform(
            deleteAs(existing, cookie)
                .header("If-Match", String.valueOf(customerVersion(customer))))
        .andExpect(status().isNoContent());
  }

  @Test
  void 분류_없는_매물_저장이_닫혀_있으면_분류를_요구하고_분류를_고르면_저장한다() throws Exception {
    String url = "/api/quick-records/properties";
    assertFieldError(
        mockMvc.perform(onceAs(url, "{\"name\":\"현장 매물\"}", cookie)), "categoryId", "REQUIRED");
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM property", Long.class)).isZero();
    mockMvc
        .perform(
            onceAs(
                url,
                "{\"name\":\"현장 매물\",\"categoryId\":" + categoryIdOf("APARTMENT") + "}",
                cookie))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.unclassified").value(false));
  }
}
