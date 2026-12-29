package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class StaffCoordinationConsentIntegrationTest extends VisitOutcomeTestBase {

  @DynamicPropertySource
  static void settings(DynamicPropertyRegistry registry) {
    LocalDate today = LocalDate.now();
    registry.add("sairo.visit.staff-coordination-enabled", () -> true);
    registry.add("sairo.privacy.subprocessing-consent.enabled", () -> true);
    registry.add(
        "sairo.privacy.subprocessing-consent.post-grace-policy",
        () -> "RESTRICT_NEW_CUSTOMER_DATA_WRITES");
    registry.add(
        "sairo.privacy.subprocessing-consent.effective-on", () -> today.minusDays(10).toString());
    registry.add(
        "sairo.privacy.subprocessing-consent.grace-ends-on", () -> today.plusDays(20).toString());
  }

  private void restrict(RequestFixture f) {
    jdbcTemplate.update(
        "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " requested_office_name, requested_representative_name,"
            + " requested_representative_phone, requested_address,"
            + " applicant_registration_relation, resulting_office_id, reviewed_at)"
            + " VALUES (?, 'APPROVED', 'INDIVIDUAL', '서울', ?, '1234567890', '사무소', '홍대표',"
            + " '010-0000-0000', '서울', '대표', ?, now())",
        f.owner().user().getId(),
        "LIC-" + f.owner().office().getId(),
        f.owner().office().getId());
  }

  @Test
  void 필수_동의가_없는_사무소는_고객_시간과_동행_고객과_전화_동의를_새로_저장하지_못한다() throws Exception {
    RequestFixture f = requestFixture();
    long officeId = f.owner().office().getId();
    long membershipId = f.owner().membership().getId();
    long kept = insertCustomer(officeId, membershipId, "박기존");
    long added = insertCustomer(officeId, membershipId, "박신규");
    String base = coordinationUrl(f.coordinationId());
    mockMvc
        .perform(
            jsonPostAs(base + "/companions", "{\"customerId\":" + kept + "}", f.cookie())
                .header("If-Match", String.valueOf(coordinationVersion(f.coordinationId()))))
        .andExpect(status().isOk());
    restrict(f);
    String day = today().plusDays(3).toString();
    String contact = minutesAgo(5);

    Map<String, String> saves =
        Map.of(
            "/customer-availability",
            "{\"contactMethod\":\"PHONE\",\"heardAt\":\""
                + contact
                + "\",\"timeSlots\":[{\"startsAt\":\""
                + day
                + "T13:00:00+09:00\",\"endsAt\":\""
                + day
                + "T15:00:00+09:00\"}]}",
            "/companions",
            "{\"customerId\":" + added + "}",
            "/phone-confirmations",
            "{\"candidatePropertyId\":"
                + f.candidateId()
                + ",\"startAt\":\""
                + day
                + "T10:00:00+09:00\",\"endAt\":\""
                + day
                + "T10:30:00+09:00\",\"recordKind\":\"PHONE_AGREED\","
                + "\"approverConsentMethod\":\"PHONE\",\"approverConsentedAt\":\""
                + contact
                + "\",\"customerConsentMethod\":\"PHONE\",\"customerConsentedAt\":\""
                + contact
                + "\"}");
    for (Map.Entry<String, String> save : saves.entrySet()) {
      assertError(
          mockMvc.perform(
              jsonPostAs(base + save.getKey(), save.getValue(), f.cookie())
                  .header("If-Match", String.valueOf(coordinationVersion(f.coordinationId())))),
          ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    }

    assertThat(count("SELECT count(*) FROM visit_staff_availability")).isZero();
    assertThat(count("SELECT count(*) FROM visit_contact_record")).isZero();
    assertThat(count("SELECT count(*) FROM visit_schedule_item")).isZero();
    mockMvc
        .perform(
            deleteAs(base + "/companions/" + kept, f.cookie())
                .header("If-Match", String.valueOf(coordinationVersion(f.coordinationId()))))
        .andExpect(status().isOk());
    assertThat(count("SELECT count(*) FROM visit_coordination_companion")).isZero();
  }
}
