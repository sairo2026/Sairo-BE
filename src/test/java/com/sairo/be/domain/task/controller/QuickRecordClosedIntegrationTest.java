package com.sairo.be.domain.task.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@IntegrationTest
@TestPropertySource(properties = "sairo.quick-record.enabled=false")
class QuickRecordClosedIntegrationTest extends CustomerIntegrationTestBase {

  private static final String BASE = "/api/quick-records";

  private List<Map<String, Object>> rows(String table) {
    return jdbcTemplate.queryForList("SELECT * FROM " + table + " ORDER BY 1");
  }

  @Test
  void 빠른_저장이_닫혀_있으면_남은_기록이_있어도_모든_주소가_막히고_아무것도_바뀌지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long customer = insertCustomer(office, member, "남은 고객");
    jdbcTemplate.update(
        "INSERT INTO office_customer_intake_default (office_id, data_source, processing_basis,"
            + " data_purpose, retention_months, updated_by_membership_id, updated_at) VALUES (?,"
            + " '전화', 'CONSENT', '상담', 12, ?, now())",
        office,
        member);
    long record =
        jdbcTemplate.queryForObject(
            "INSERT INTO quick_record (office_id, customer_id, created_by_membership_id,"
                + " created_at) VALUES (?, ?, ?, now()) RETURNING id",
            Long.class,
            office,
            customer,
            member);
    List<String> tables =
        List.of("office_customer_intake_default", "quick_record", "customer", "property");
    List<List<Map<String, Object>>> before = tables.stream().map(this::rows).toList();

    for (MockHttpServletRequestBuilder request :
        List.of(
            authedGet(BASE, cookie),
            authedGet(BASE + "/customer-defaults", cookie),
            jsonPutAs(
                BASE + "/customer-defaults",
                "{\"dataSource\":\"전화 문의\",\"processingBasis\":\"CONTRACT_PERFORMANCE\","
                    + "\"dataPurpose\":\"매물 상담\",\"retentionMonths\":12}",
                cookie,
                1),
            onceAs(BASE + "/customers", "{\"name\":\"빠른 고객\"}", cookie),
            onceAs(
                BASE + "/properties",
                "{\"name\":\"현장 매물\",\"categoryId\":" + categoryIdOf("APARTMENT") + "}",
                cookie),
            jsonPostAs(BASE + "/" + record + "/complete", "", cookie))) {
      assertError(mockMvc.perform(request), ErrorCode.FEATURE_NOT_OPEN);
    }

    assertThat(tables.stream().map(this::rows).toList()).isEqualTo(before);
    mockMvc
        .perform(authedGet("/api/work/features", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.quickRecords").value(false))
        .andExpect(jsonPath("$.unclassifiedProperty").value(false));
  }

  @Test
  void 빠른_저장이_닫혀_있으면_고객_번호_확인은_지금과_같다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long member = owner.membership().getId();
    for (String phone : List.of("10 1234 5678", "(10) 1234-5678", "101234567")) {
      long id = createCustomer(cookie, "번호 고객", phone, member);
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT phone FROM customer WHERE id = ?", String.class, id))
          .isEqualTo(phone);
      mockMvc
          .perform(
              jsonPatchAs(
                  "/api/customers/" + id,
                  "{\"secondaryPhone\":\"" + phone + "\"}",
                  cookie,
                  customerVersion(id)))
          .andExpect(status().isOk());
    }
    for (String phone : List.of("1012345678", "10-1234-5678")) {
      assertError(
          mockMvc.perform(
              jsonPostAs("/api/customers", customerBody("번호 고객", phone, member, ""), cookie)),
          ErrorCode.SENSITIVE_DATA_DETECTED);
    }
  }

  @Test
  void 빠른_저장이_닫혀_있으면_고객을_합쳐도_남은_기록을_건드리지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long kept = insertCustomer(office, member, "남는 고객");
    long merged = insertCustomer(office, member, "합쳐질 고객");
    jdbcTemplate.update(
        "INSERT INTO quick_record (office_id, customer_id, created_by_membership_id, created_at)"
            + " VALUES (?, ?, ?, now())",
        office,
        merged,
        member);
    var before = rows("quick_record");
    mergeCustomers(cookie, kept, merged);
    assertThat(rows("quick_record")).isEqualTo(before);
  }
}
