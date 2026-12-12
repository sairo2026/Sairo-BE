package com.sairo.be.domain.visit.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

@IntegrationTest
class CustomerLinkRetentionShortenIntegrationTest extends VisitIntegrationTestBase {

  private record Setup(Cookie staff, long coordinationId) {}

  private Setup setup() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie staff = cookieOf(owner);
    long customerId = createCustomer(staff, "보관 QA", "010-3333-4444", owner.membership().getId());
    LocalDate start = today().plusDays(10);
    long coordinationId =
        createCoordination(staff, customerId, null, start, start.plusDays(3), newProperty(staff))
            .get("coordinationId")
            .longValue();
    issueToken(staff, coordinationId);
    return new Setup(staff, coordinationId);
  }

  private LocalDate retentionOf(long coordinationId) {
    return jdbcTemplate.queryForObject(
        "SELECT min(retention_until) FROM visit_customer_link WHERE coordination_id = ?",
        LocalDate.class,
        coordinationId);
  }

  @Test
  void 조율을_취소하면_고객_링크_보관_기한이_취소일_기준으로_줄어든다() throws Exception {
    Setup s = setup();
    LocalDate before = retentionOf(s.coordinationId());
    assertThat(before).isAfter(today().plusDays(90));

    mockMvc
        .perform(
            jsonPostAs(
                    "/api/visit-coordinations/" + s.coordinationId() + "/cancel", "{}", s.staff())
                .header("If-Match", String.valueOf(coordinationVersion(s.coordinationId()))))
        .andExpect(status().isOk());

    assertThat(retentionOf(s.coordinationId())).isEqualTo(today().plusDays(90)).isBefore(before);
  }

  @Test
  void 링크를_다시_발급하면_이전_링크_기한만_줄고_새_링크는_그대로다() throws Exception {
    Setup s = setup();
    LocalDate before = retentionOf(s.coordinationId());

    mockMvc
        .perform(
            jsonPostAs(
                "/api/visit-coordinations/" + s.coordinationId() + "/customer-link/reissue",
                "",
                s.staff()))
        .andExpect(status().isOk());

    assertThat(retentionOf(s.coordinationId())).isEqualTo(today().plusDays(90));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT retention_until FROM visit_customer_link WHERE coordination_id = ?"
                    + " AND revoked_at IS NULL",
                LocalDate.class,
                s.coordinationId()))
        .isEqualTo(before);
  }
}
