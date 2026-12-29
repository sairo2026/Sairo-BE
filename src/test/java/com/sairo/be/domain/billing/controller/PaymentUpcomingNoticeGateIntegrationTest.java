package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;

import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.billing.service.PlanNoticeJobService;
import com.sairo.be.support.IntegrationTest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
class PaymentUpcomingNoticeGateIntegrationTest extends PaymentTestBase {

  @Autowired private PlanNoticeJobService planNoticeJobs;
  @Autowired private BillingJobService jobService;
  @MockitoSpyBean private LiveChargingGuard guard;

  private List<String> payments(long userId) {
    return jdbcTemplate.queryForList(
        "SELECT message FROM notification WHERE recipient_user_id = ? AND notification_type ="
            + " 'PAYMENT' ORDER BY id",
        String.class,
        userId);
  }

  private long totalNotices(long userId) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM notification WHERE recipient_user_id = ?", Long.class, userId);
  }

  private Ready dueInThreeDays(boolean consent, boolean key) {
    return ready(
        seed -> seed.status("ACTIVE").period(daysFromNow(-27), daysFromNow(3)), consent, key);
  }

  private void closeCharging() {
    doReturn(false).when(guard).canRunScheduledCharges();
  }

  @Test
  void 결제수단과_동의가_있고_청구가_열려_있으면_결제_예정을_한_번만_알린다() {
    Ready ready = dueInThreeDays(true, true);
    long userId = ready.owner().user().getId();
    Instant now = Instant.now();
    planNoticeJobs.runPaymentUpcomingNotices(now);
    planNoticeJobs.runPaymentUpcomingNotices(now);

    List<String> notices = payments(userId);
    assertThat(notices).hasSize(1);
    assertThat(notices.getFirst()).contains("결제됩니다");
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT d.email_body FROM notification n JOIN notification_delivery d"
                    + " ON d.notification_id = n.id WHERE n.recipient_user_id = ?"
                    + " AND d.email_body IS NOT NULL",
                String.class,
                userId))
        .singleElement()
        .asString()
        .contains("39,900원");
  }

  @Test
  void 끝_네_자리를_모르는_카드의_결제_예정_안내에는_가려진_번호를_쓰지_않는다() {
    Ready ready = dueInThreeDays(true, true);
    jdbcTemplate.update(
        "UPDATE billing_customer SET card_last4 = '159*' WHERE office_id = ?",
        ready.owner().office().getId());
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    assertThat(payments(ready.owner().user().getId()))
        .singleElement()
        .asString()
        .contains("결제됩니다")
        .doesNotContain("159")
        .doesNotContain("끝자리");
  }

  @Test
  void 청구가_닫혀_있으면_아무것도_보내지_않고_열린_뒤_같은_기간_안에_한_번_보낸다() {
    Ready ready = dueInThreeDays(true, true);
    long userId = ready.owner().user().getId();
    closeCharging();
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    assertThat(totalNotices(userId)).isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM system_job_run WHERE job_name LIKE 'billing-payment-%'",
                Long.class))
        .isZero();

    Mockito.reset(guard);
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());
    assertThat(payments(userId)).hasSize(1);
  }

  @Test
  void 개방_대상이_아닌_사무소에는_보내지_않는다() {
    Ready ready = dueInThreeDays(true, true);
    long userId = ready.owner().user().getId();
    doReturn(false).when(guard).officeAllowedForScheduledRun(anyLong());
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    assertThat(totalNotices(userId)).isZero();
  }

  @Test
  void 결제수단이_없으면_결제_예정_대신_결제수단_등록_안내를_한_번만_보낸다() {
    Ready ready = dueInThreeDays(true, false);
    long userId = ready.owner().user().getId();
    Instant now = Instant.now();
    planNoticeJobs.runPaymentUpcomingNotices(now);
    planNoticeJobs.runPaymentUpcomingNotices(now);

    List<String> notices = payments(userId);
    assertThat(notices).hasSize(1);
    assertThat(notices.getFirst()).contains("결제수단 등록이 필요합니다").doesNotContain("결제됩니다");
  }

  @Test
  void 결제수단_등록_안내_뒤_카드를_등록하면_결제_예정_안내가_이어서_나간다() {
    Ready ready = dueInThreeDays(true, false);
    long userId = ready.owner().user().getId();
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());
    fixtures.billingCustomerWithKey(
        ready.owner().office().getId(),
        "customer-key-" + ready.owner().office().getId(),
        billingKeyCipher.encrypt(BILLING_KEY));
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    List<String> notices = payments(userId);
    assertThat(notices).hasSize(2);
    assertThat(notices.getFirst()).contains("결제수단 등록이 필요합니다");
    assertThat(notices.getLast()).contains("결제됩니다");
  }

  @Test
  void 결제수단이_없고_청구가_닫혀_있으면_등록_안내도_보내지_않는다() {
    Ready ready = dueInThreeDays(true, false);
    closeCharging();
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    assertThat(totalNotices(ready.owner().user().getId())).isZero();
  }

  @Test
  void 해지_예약이_있으면_어떤_결제_안내도_보내지_않는다() {
    Ready ready = dueInThreeDays(true, true);
    jdbcTemplate.update(
        "INSERT INTO subscription_cancellation (subscription_id, requested_at, effective_at,"
            + " cancelled_by_membership_id) VALUES (?, ?, ?, ?)",
        ready.subscriptionId(),
        Timestamp.from(Instant.now()),
        Timestamp.from(daysFromNow(3)),
        ready.owner().membership().getId());
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    assertThat(totalNotices(ready.owner().user().getId())).isZero();
  }

  @Test
  void 구매_동의가_없으면_결제_예정이나_결제수단_안내_대신_동의_요청만_보낸다() {
    Ready ready = dueInThreeDays(false, false);
    long userId = ready.owner().user().getId();
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    assertThat(payments(userId)).isEmpty();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT message FROM notification WHERE recipient_user_id = ? AND"
                    + " notification_type = 'PLAN_CHANGED'",
                String.class,
                userId))
        .singleElement()
        .asString()
        .contains("구매 동의가 필요합니다");
  }

  @Test
  void 구매_동의가_없어도_청구가_닫혀_있으면_동의_요청을_보내지_않는다() {
    Ready ready = dueInThreeDays(false, true);
    closeCharging();
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    assertThat(totalNotices(ready.owner().user().getId())).isZero();
  }

  @Test
  void 일반_무료_종료_안내는_청구가_닫혀_있으면_자동_전환을_약속하지_않고_열리면_보낸다() {
    long event =
        fixtures.trialEvent(
            "GENERAL", "DURATION", daysFromNow(-90), daysFromNow(60), null, "ACTIVE");
    Ready ready =
        ready(
            seed -> seed.status("TRIAL").trial(event, daysFromNow(-55), daysFromNow(5)),
            true,
            true);
    long userId = ready.owner().user().getId();
    closeCharging();
    jobService.runTrialEndingNotices(Instant.now());
    assertThat(totalNotices(userId)).isZero();

    Mockito.reset(guard);
    jobService.runTrialEndingNotices(Instant.now());
    jobService.runTrialEndingNotices(Instant.now());
    assertThat(totalNotices(userId)).isEqualTo(1L);
  }
}
