package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.billing.service.PlanNoticeJobService;
import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.support.IntegrationTest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;

@IntegrationTest
class ScheduledChargeOfficeOpeningIntegrationTest extends PaymentTestBase {

  private static final long ENVIRONMENT_OFFICE = 987_654L;

  @Autowired private LiveChargingGuard guard;
  @Autowired private BillingJobService jobService;
  @Autowired private PlanNoticeJobService planNoticeJobs;

  private Object originalLiveKey;
  private Object originalProperties;
  private Object originalOffices;
  private Object originalPublic;

  @BeforeEach
  void liveEnvironmentWithoutPublicOpening() {
    originalLiveKey = ReflectionTestUtils.getField(guard, "liveKey");
    originalProperties = ReflectionTestUtils.getField(guard, "billingProperties");
    originalOffices = ReflectionTestUtils.getField(guard, "testOfficeIds");
    originalPublic = ReflectionTestUtils.getField(guard, "publicLiveBillingEnabled");
    ReflectionTestUtils.setField(guard, "liveKey", true);
    ReflectionTestUtils.setField(
        guard,
        "billingProperties",
        new BillingProperties(1000, Duration.ofMinutes(15), true, "", "", List.of()));
    ReflectionTestUtils.setField(guard, "testOfficeIds", Set.of(ENVIRONMENT_OFFICE));
    ReflectionTestUtils.setField(guard, "publicLiveBillingEnabled", false);
  }

  @AfterEach
  void restoreGuard() {
    ReflectionTestUtils.setField(guard, "liveKey", originalLiveKey);
    ReflectionTestUtils.setField(guard, "billingProperties", originalProperties);
    ReflectionTestUtils.setField(guard, "testOfficeIds", originalOffices);
    ReflectionTestUtils.setField(guard, "publicLiveBillingEnabled", originalPublic);
  }

  private void openOffice(long officeId) {
    jdbcTemplate.update(
        "INSERT INTO billing_live_office_opening_event (office_id, action, operator_id, reason)"
            + " VALUES (?, 'OPEN', ?, '시험')",
        officeId,
        fixtures.creatorOperator());
  }

  private long invoices(long officeId) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM billing_invoice WHERE office_id = ?", Long.class, officeId);
  }

  private long paymentNotices(long userId) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM notification WHERE recipient_user_id = ? AND notification_type ="
            + " 'PAYMENT'",
        Long.class,
        userId);
  }

  @Test
  void 개방한_사무소만_자동_갱신_청구되고_열기_전에는_청구되지_않는다() {
    Ready opened =
        ready(seed -> seed.status("ACTIVE").period(daysFromNow(-31), daysFromNow(-1)), true, true);
    Ready closed =
        ready(seed -> seed.status("ACTIVE").period(daysFromNow(-31), daysFromNow(-1)), true, true);
    long openedOffice = opened.owner().office().getId();
    long closedOffice = closed.owner().office().getId();

    jobService.runRenewals(Instant.now());

    assertThat(invoices(openedOffice)).isZero();
    assertThat(invoices(closedOffice)).isZero();
    assertThat(paymentGateway.charges()).isEmpty();

    openOffice(openedOffice);
    jobService.runRenewals(Instant.now());

    assertThat(invoices(openedOffice)).isEqualTo(1L);
    assertThat(invoices(closedOffice)).isZero();
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void 개방한_사무소에만_결제_예정_안내가_나간다() {
    Ready opened =
        ready(seed -> seed.status("ACTIVE").period(daysFromNow(-27), daysFromNow(3)), true, true);
    Ready closed =
        ready(seed -> seed.status("ACTIVE").period(daysFromNow(-27), daysFromNow(3)), true, true);
    openOffice(opened.owner().office().getId());

    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    assertThat(paymentNotices(opened.owner().user().getId())).isEqualTo(1L);
    assertThat(paymentNotices(closed.owner().user().getId())).isZero();
  }
}
