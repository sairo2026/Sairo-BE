package com.sairo.be.domain.visit.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(
    properties =
        "sairo.privacy.guest-consent.subject-hmac-secret=guest-consent-test-subject-secret-0123456789")
class GuestConsentFlagOffWithKeyIntegrationTest extends VisitIntegrationTestBase {

  @Test
  void 플래그가_꺼져_있고_키가_있으면_철회는_선호를_지우고_철회_증거도_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie staff = cookieOf(owner);
    long customerId = createCustomer(staff, "꺼짐 QA", "010-7777-2022", owner.membership().getId());
    LocalDate start = today().plusDays(10);
    long coordinationId =
        createCoordination(staff, customerId, null, start, start.plusDays(3), newProperty(staff))
            .get("coordinationId")
            .longValue();
    String token = issueToken(staff, coordinationId);
    jdbcTemplate.update(
        "INSERT INTO customer_visit_preference (office_id, customer_id, preferred_weekdays,"
            + " preferred_start_time, preferred_end_time, active, retention_until, confirmed_at,"
            + " updated_at, version) VALUES (?, ?, 'MONDAY', '10:00', '18:00', true,"
            + " CURRENT_DATE + 30, now(), now(), 1)",
        owner.office().getId(),
        customerId);

    mockMvc
        .perform(authedGet("/api/public/customer-visit-links/" + token + "/consents", null))
        .andExpect(jsonPath("$.enabled").value(false));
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
    List<Map<String, Object>> events =
        jdbcTemplate.queryForList(
            "SELECT event_type FROM guest_privacy_consent_event WHERE office_id = ?",
            owner.office().getId());
    assertThat(events).extracting(row -> row.get("event_type")).containsExactly("WITHDRAWAL");
  }
}
