package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;

import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.FlatRateTerms;
import com.sairo.be.domain.billing.repository.PromotionRepository;
import com.sairo.be.domain.billing.service.PlanNoticeJobService;
import com.sairo.be.support.IntegrationTest;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
class PaymentUpcomingNoticeIssuerParityIntegrationTest extends PaymentTestBase {

  @Autowired private PlanNoticeJobService planNoticeJobs;
  @MockitoSpyBean private BillingQueryRepository queries;
  @MockitoSpyBean private PromotionRepository promotions;

  private Ready dueInThreeDays(boolean consent, boolean key) {
    return ready(
        seed -> seed.status("ACTIVE").period(daysFromNow(-27), daysFromNow(3)), consent, key);
  }

  private List<String> payments(long userId) {
    return jdbcTemplate.queryForList(
        "SELECT message FROM notification WHERE recipient_user_id = ? AND notification_type ="
            + " 'PAYMENT' ORDER BY id",
        String.class,
        userId);
  }

  private long notices(long userId) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM notification WHERE recipient_user_id = ?", Long.class, userId);
  }

  private void flatRate(boolean paidConsent, boolean chargeable) {
    FlatRateTerms terms =
        new FlatRateTerms(
            UUID.randomUUID(), "GENERAL_FIRST_PAID", "PERSONAL", 1, 5, 39_900L, 3_627L, 1000, "v");
    doReturn(true).when(queries).hasFlatRateContract(anyLong());
    doReturn(Optional.of(terms)).when(queries).findFlatRateTerms(anyLong());
    doReturn(paidConsent).when(queries).hasFlatRatePaidConsent(anyLong());
    doReturn(chargeable).when(queries).flatRatePaidConsentChargeable(anyLong());
  }

  @Test
  void 정액_계약의_청구_조건이_모두_갖춰지면_결제_예정을_알린다() {
    Ready ready = dueInThreeDays(true, true);
    flatRate(true, true);
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    assertThat(payments(ready.owner().user().getId())).singleElement().asString().contains("결제됩니다");
  }

  @Test
  void 정액_계약의_결제_동의_행이_없으면_알리지_않는다() {
    Ready ready = dueInThreeDays(true, true);
    flatRate(false, true);
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    assertThat(notices(ready.owner().user().getId())).isZero();
  }

  @Test
  void 정액_계약의_동의가_청구_가능하지_않으면_알리지_않는다() {
    Ready ready = dueInThreeDays(true, true);
    flatRate(true, false);
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    assertThat(notices(ready.owner().user().getId())).isZero();
  }

  @Test
  void 대사가_필요한_혜택이_있으면_알리지_않는다() {
    Ready ready = dueInThreeDays(true, true);
    doReturn(true).when(promotions).requiresReconciliation(anyLong());
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    assertThat(notices(ready.owner().user().getId())).isZero();
  }

  @Test
  void 동의_요청_안내_뒤_동의와_카드가_갖춰지면_결제_예정이_같은_기간에_이어서_나간다() {
    Ready ready = dueInThreeDays(false, true);
    long userId = ready.owner().user().getId();
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());
    assertThat(payments(userId)).isEmpty();
    assertThat(notices(userId)).isEqualTo(1L);

    fixtures.consent(
        ready.subscriptionId(),
        userId,
        ready.owner().office().getId(),
        39_900,
        3_627,
        39_900,
        Instant.now());
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());
    planNoticeJobs.runPaymentUpcomingNotices(Instant.now());

    assertThat(payments(userId)).singleElement().asString().contains("결제됩니다");
    assertThat(notices(userId)).isEqualTo(2L);
  }
}
