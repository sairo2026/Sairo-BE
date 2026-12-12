package com.sairo.be.domain.visit.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

@IntegrationTest
class GuestConsentFlagOffIntegrationTest extends VisitIntegrationTestBase {

  private String link(Cookie staff, long customerId) throws Exception {
    LocalDate start = today().plusDays(10);
    long coordinationId =
        createCoordination(staff, customerId, null, start, start.plusDays(3), newProperty(staff))
            .get("coordinationId")
            .longValue();
    return issueToken(staff, coordinationId);
  }

  @Test
  void 플래그가_꺼져_있으면_키_없이도_조회는_enabled_false로_답한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie staff = cookieOf(owner);
    long customerId = createCustomer(staff, "꺼짐 QA", "010-7777-2020", owner.membership().getId());
    String token = link(staff, customerId);

    mockMvc
        .perform(authedGet("/api/public/customer-visit-links/" + token + "/consents", null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.purposes").isEmpty());
  }

  @Test
  void 플래그가_꺼져_있어도_철회는_저장된_선호를_지우고_증거는_남기지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie staff = cookieOf(owner);
    long customerId = createCustomer(staff, "꺼짐 QA", "010-7777-2021", owner.membership().getId());
    String token = link(staff, customerId);
    jdbcTemplate.update(
        "INSERT INTO customer_visit_preference (office_id, customer_id, preferred_weekdays,"
            + " preferred_start_time, preferred_end_time, active, retention_until, confirmed_at,"
            + " updated_at, version) VALUES (?, ?, 'MONDAY', '10:00', '18:00', true,"
            + " CURRENT_DATE + 30, now(), now(), 1)",
        owner.office().getId(),
        customerId);

    mockMvc
        .perform(
            jsonPostAs(
                "/api/public/customer-visit-links/" + token + "/consents/withdrawals",
                "{\"purposeCodes\":[\"CUSTOMER_DEFAULT_VISIT_PREFERENCE\"]}",
                null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.changed").value(true))
        .andExpect(jsonPath("$.status.enabled").value(false));

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT active FROM customer_visit_preference WHERE customer_id = ?",
                Boolean.class,
                customerId))
        .isFalse();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM guest_privacy_consent_event WHERE office_id = ?",
                Long.class,
                owner.office().getId()))
        .isZero();
  }
}
