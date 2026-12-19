package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class CustomerTextConsentIntegrationTest extends CustomerIntegrationTestBase {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @DynamicPropertySource
  static void restrictionPolicy(DynamicPropertyRegistry registry) {
    var today = TimeRules.displayDate(Instant.now());
    registry.add("sairo.privacy.subprocessing-consent.enabled", () -> true);
    registry.add(
        "sairo.privacy.subprocessing-consent.post-grace-policy",
        () -> "RESTRICT_NEW_CUSTOMER_DATA_WRITES");
    registry.add(
        "sairo.privacy.subprocessing-consent.effective-on", () -> today.minusDays(10).toString());
    registry.add(
        "sairo.privacy.subprocessing-consent.grace-ends-on", () -> today.plusDays(20).toString());
  }

  @Test
  void 상담_정정은_새_연락처와_식별번호를_거절하고_같은_유형의_정정과_삭제는_유지한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var otherOffice = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long customer = createCustomer(cookie, "상담 시험", null, owner.membership().getId());
    String previous = "전화 010-9000-0101 / 기존 이메일 ALPHA@example.invalid";
    long consultation =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/customers/" + customer + "/consultations",
                            JSON.createObjectNode()
                                .put("occurredAt", "2026-09-05T14:00:00+09:00")
                                .put("consultationType", "FOLLOWUP")
                                .put("content", previous)
                                .toString(),
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("consultationId")
            .longValue();
    restrict(owner);
    String path = "/api/customer-consultations/" + consultation;
    for (String addition :
        new String[] {"010-9000-0102", "beta@example.invalid", "991332-1000000"}) {
      assertError(
              mockMvc.perform(
                  jsonPatchAs(path, correction(previous + " / " + addition, "추가 입력"), cookie, 1)),
              ErrorCode.SUBPROCESSING_CONSENT_REQUIRED)
          .andExpect(jsonPath("$.restrictedKind").value("CUSTOMER_DATA_SAVE"));
    }
    String metadata = "{\"occurredAt\":\"2026-09-05T15:00:00+09:00\",\"correctionReason\":\"%s\"}";
    assertError(
        mockMvc.perform(jsonPatchAs(path, metadata.formatted("확인 02-700-1111"), cookie, 1)),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    assertError(
        mockMvc.perform(jsonPatchAs(path, metadata.formatted("시각 정정"), cookieOf(otherOffice), 1)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT content, version FROM customer_consultation WHERE id = ?", consultation))
        .containsEntry("content", previous)
        .containsEntry("version", 1L);

    String corrected = "전화 +82 (0)10 9000 0103 / 같은 전화 010.9000.0103 / 이메일 beta@example.invalid";
    mockMvc
        .perform(jsonPatchAs(path, correction(corrected, "기존 연락처 정정"), cookie, 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content").value(corrected))
        .andExpect(jsonPath("$.version").value(2));
    mockMvc
        .perform(jsonPatchAs(path, metadata.formatted("시각 정정"), cookie, 2))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(3));
    mockMvc
        .perform(jsonPatchAs(path, correction("후속 상담 기록", "연락처 제거"), cookie, 3))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content").value("후속 상담 기록"))
        .andExpect(jsonPath("$.version").value(4));
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT correction_reason FROM customer_consultation_revision WHERE consultation_id"
                    + " = ? ORDER BY id",
                String.class,
                consultation))
        .containsExactly("기존 연락처 정정", "시각 정정", "연락처 제거");
  }

  @Test
  void 관심_매물의_빈_메모_작성과_연락처_추가는_거절하고_정정과_삭제는_허용한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long customer = createCustomer(cookie, "메모 시험", null, owner.membership().getId());
    long property = createProperty(cookie, "빈 메모", categoryIdOf("APARTMENT"));
    long otherProperty = createProperty(cookie, "기존 메모", categoryIdOf("APARTMENT"));
    long blank = interest(cookie, customer, property, null);
    String original = "전화 (02) 700-1111";
    long existing = interest(cookie, customer, otherProperty, original);
    restrict(owner);
    String blankPath = "/api/customer-property-interests/" + blank;
    String existingPath = "/api/customer-property-interests/" + existing;
    long version = customerVersion(customer);
    assertError(
        mockMvc.perform(jsonPatchAs(blankPath, "{\"note\":\"새 메모\"}", cookie, version)),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    assertError(
        mockMvc.perform(
            jsonPatchAs(
                existingPath,
                JSON.createObjectNode().put("note", original + " / 새 전화 070-9000-0102").toString(),
                cookie,
                version)),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    assertThat(customerVersion(customer)).isEqualTo(version);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT note FROM customer_property_interest WHERE id = ?", String.class, blank))
        .isNull();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT note FROM customer_property_interest WHERE id = ?", String.class, existing))
        .isEqualTo(original);

    mockMvc
        .perform(jsonPatchAs(blankPath, "{\"endDate\":\"2026-09-10\"}", cookie, version))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.endDate").value("2026-09-10"));
    mockMvc
        .perform(
            jsonPatchAs(
                existingPath,
                "{\"note\":\"전화 +82 2 700-1112\"}",
                cookie,
                customerVersion(customer)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.note").value("전화 +82 2 700-1112"));
    mockMvc
        .perform(jsonPatchAs(existingPath, "{\"note\":null}", cookie, customerVersion(customer)))
        .andExpect(status().isOk());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT note FROM customer_property_interest WHERE id = ?", String.class, existing))
        .isNull();
  }

  private long interest(Cookie cookie, long customer, long property, String note) throws Exception {
    var body = JSON.createObjectNode().put("propertyId", property).put("startDate", "2026-09-01");
    if (note != null) {
      body.put("note", note);
    }
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/customers/" + customer + "/property-interests",
                        body.toString(),
                        cookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("interestId")
        .longValue();
  }

  private void restrict(TestData.Staff owner) {
    jdbcTemplate.update(
        """
        INSERT INTO office_registration (applicant_user_id, status, entity_type,
          registration_authority, real_estate_license_number, business_registration_number,
          requested_office_name, requested_representative_name, requested_representative_phone,
          requested_address, applicant_registration_relation, resulting_office_id, reviewed_at)
        VALUES (?, 'APPROVED', 'INDIVIDUAL', '서울', ?, '1234567890', '시험 사무소',
          '시험 대표', '010-0000-0000', '서울', '대표', ?, now())
        """,
        owner.user().getId(),
        "C3-TEXT-" + owner.office().getId(),
        owner.office().getId());
  }

  private static String correction(String content, String reason) {
    return JSON.createObjectNode()
        .put("content", content)
        .put("correctionReason", reason)
        .toString();
  }
}
