package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;

@IntegrationTest
class SeatPlanIntegrationTest extends PropertyIntegrationTestBase {

  private static final String CAPACITY = "/api/subscriptions/seat-capacity";

  @ParameterizedTest
  @CsvSource({"PERSONAL,1,39000", "PRO,3,59000", "BUSINESS,5,79000"})
  void existingOwnerAndDeputiesCountToTheSameSeatLimit(String plan, int limit, long price)
      throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    long officeId = owner.office().getId();
    mockMvc
        .perform(authedGet(CAPACITY, cookie))
        .andExpect(jsonPath("$.contractStatus").value("LEGACY"))
        .andExpect(jsonPath("$.occupiedSeats").value(1));
    recordTerm(officeId, plan, limit, price);
    for (int added = 1; added < limit; added++) {
      long pending = pendingDeputy(officeId);
      activate(pending);
    }
    mockMvc
        .perform(authedGet(CAPACITY, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.planCode").value(plan))
        .andExpect(jsonPath("$.memberLimit").value(limit))
        .andExpect(jsonPath("$.occupiedSeats").value(limit))
        .andExpect(jsonPath("$.remainingSeats").value(0));
    long next = pendingDeputy(officeId);
    assertError(
        mockMvc.perform(jsonPostAs("/api/memberships/" + next + "/approve", "", cookie)),
        ErrorCode.OFFICE_SEAT_LIMIT_EXCEEDED);
    assertThat(statusOf(next)).isEqualTo("PENDING");
  }

  @Test
  void finalSeatCannotBeTakenByTwoConcurrentAdmissions() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    recordTerm(officeId, "PRO", 3, 59000);
    activate(pendingDeputy(officeId));
    long first = pendingDeputy(officeId);
    long second = pendingDeputy(officeId);
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var a = pool.submit(() -> tryActivate(start, first));
      var b = pool.submit(() -> tryActivate(start, second));
      start.countDown();
      assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder("APPROVED", "23P50");
    }
    assertThat(List.of(statusOf(first), statusOf(second)))
        .containsExactlyInAnyOrder("APPROVED", "PENDING");
  }

  @Test
  void suspendedMembershipReleasesSeatButReinstatementStillChecksCapacity() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    recordTerm(officeId, "PRO", 3, 59000);
    long suspended = pendingDeputy(officeId);
    activate(suspended);
    activate(pendingDeputy(officeId));
    var cookie = cookieOf(owner);
    mockMvc
        .perform(
            jsonPostAs(
                "/api/memberships/" + suspended + "/suspend",
                "{\"reason\":\"QA suspension\"}",
                cookie))
        .andExpect(status().isOk());
    activate(pendingDeputy(officeId));
    assertError(
        mockMvc.perform(jsonPostAs("/api/memberships/" + suspended + "/reinstate", "", cookie)),
        ErrorCode.OFFICE_SEAT_LIMIT_EXCEEDED);
    assertThat(statusOf(suspended)).isEqualTo("SUSPENDED");
  }

  @Test
  void upgradedSeatsCanBeUsedAndDowngradeCannotDisplaceExistingMembers() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    recordTerm(officeId, "PERSONAL", 1, 39000);
    recordTerm(officeId, "PRO", 3, 59000);
    long pending = pendingDeputy(officeId);
    activate(pending);
    assertThatThrownBy(() -> recordTerm(officeId, "PERSONAL", 1, 39000))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> recordTerm(officeId, "PRO", 3, 1))
        .isInstanceOf(DataIntegrityViolationException.class);
    recordTerm(officeId, "BUSINESS_MAX", 9, 128000);
    mockMvc
        .perform(authedGet(CAPACITY, cookieOf(owner)))
        .andExpect(jsonPath("$.planCode").value("BUSINESS_MAX"))
        .andExpect(jsonPath("$.remainingSeats").value(7))
        .andExpect(jsonPath("$.monthlyAmountWon").value(128000));
    var other = newStaff(OfficeMembershipRole.OWNER);
    mockMvc
        .perform(authedGet(CAPACITY, cookieOf(other)))
        .andExpect(jsonPath("$.contractStatus").value("LEGACY"))
        .andExpect(jsonPath("$.monthlyAmountWon").isEmpty());
    mockMvc
        .perform(authedGet("/api/billing/seat-plan-preview", cookieOf(other)))
        .andExpect(jsonPath("$[3].code").value("BUSINESS_MAX"))
        .andExpect(jsonPath("$[3].monthlyAmountWon").isEmpty())
        .andExpect(jsonPath("$[3].availableForPurchase").value(false));
  }

  private void recordTerm(long office, String plan, int limit, long amount) {
    jdbcTemplate.update(
        """
        INSERT INTO billing_office_seat_term
          (office_id,plan_code,member_limit,monthly_amount_won,terms_code,terms_version,agreement_reference)
        VALUES (?,?,?,?,'TOS','2026-09-01','isolated-test-agreement')
        """,
        office,
        plan,
        limit,
        amount);
  }

  private long pendingDeputy(long office) {
    var user = appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build());
    return jdbcTemplate.queryForObject(
        """
        INSERT INTO office_membership
          (office_id,user_id,role,status,request_source,employment_report_confirmed,training_confirmed)
        VALUES (?,?,'DEPUTY','PENDING','REQUEST',true,true) RETURNING id
        """,
        Long.class,
        office,
        user.getId());
  }

  private void activate(long id) {
    jdbcTemplate.update(
        "UPDATE office_membership SET status='APPROVED',approved_at=now() WHERE id=?", id);
  }

  private String statusOf(long id) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM office_membership WHERE id=?", String.class, id);
  }

  private String tryActivate(CountDownLatch start, long id) throws InterruptedException {
    if (!start.await(5, TimeUnit.SECONDS)) {
      throw new IllegalStateException("동시 승인 시작 신호가 없습니다");
    }
    try {
      activate(id);
      return "APPROVED";
    } catch (DataIntegrityViolationException exception) {
      return ((SQLException) exception.getMostSpecificCause()).getSQLState();
    }
  }
}
