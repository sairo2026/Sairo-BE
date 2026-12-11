package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.PlanNoticeJobService;
import com.sairo.be.support.IntegrationTest;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class InternalTestOfficeJobExclusionIntegrationTest extends PaymentTestBase {

  @Autowired private BillingJobService jobService;
  @Autowired private PlanNoticeJobService planNoticeJobs;

  private void record(long officeId, String action) {
    jdbcTemplate.update(
        "INSERT INTO billing_internal_test_office_event (office_id, action, operator_id, reason)"
            + " VALUES (?, ?, ?, '시험')",
        officeId,
        action,
        fixtures.creatorOperator());
  }

  private long invoices(long officeId) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM billing_invoice WHERE office_id = ?", Long.class, officeId);
  }

  @Test
  void 내부_시험_사무소는_자동_갱신_청구에서_빠지고_해제하면_다시_들어온다() {
    Ready ready =
        ready(seed -> seed.status("ACTIVE").period(daysFromNow(-31), daysFromNow(-1)), true, true);
    long officeId = ready.owner().office().getId();
    record(officeId, "CLASSIFY");

    jobService.runRenewals(Instant.now());

    assertThat(invoices(officeId)).isZero();
    assertThat(paymentGateway.charges()).isEmpty();

    record(officeId, "RELEASE");
    jobService.runRenewals(Instant.now());

    assertThat(invoices(officeId)).isEqualTo(1L);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void 내부_시험_사무소에는_결제_예정_안내를_보내지_않고_해제하면_보낸다() {
    Ready ready =
        ready(seed -> seed.status("ACTIVE").period(daysFromNow(-27), daysFromNow(3)), true, true);
    long officeId = ready.owner().office().getId();
    long userId = ready.owner().user().getId();
    record(officeId, "CLASSIFY");

    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification WHERE recipient_user_id = ?",
                Long.class,
                userId))
        .isZero();

    record(officeId, "RELEASE");
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification WHERE recipient_user_id = ? AND"
                    + " notification_type = 'PAYMENT'",
                Long.class,
                userId))
        .isEqualTo(1L);
  }

  @Test
  void 다른_사무소의_분류는_영향을_주지_않는다() {
    Ready test =
        ready(seed -> seed.status("ACTIVE").period(daysFromNow(-31), daysFromNow(-1)), true, true);
    Ready real =
        ready(seed -> seed.status("ACTIVE").period(daysFromNow(-31), daysFromNow(-1)), true, true);
    record(test.owner().office().getId(), "CLASSIFY");

    jobService.runRenewals(Instant.now());

    assertThat(invoices(test.owner().office().getId())).isZero();
    assertThat(invoices(real.owner().office().getId())).isEqualTo(1L);
  }
}
