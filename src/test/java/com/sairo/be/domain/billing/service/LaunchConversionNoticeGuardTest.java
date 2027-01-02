package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.entity.BillingCustomer;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionCancellation;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.LaunchRenewalNotice;
import com.sairo.be.domain.billing.repository.PriceChangeNoticeRepository;
import com.sairo.be.domain.billing.repository.SubscriptionCancellationRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.repository.UnapprovedOfficeCharges.StoppedSubscriptions;
import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.support.AdvisoryLock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionTemplate;

class LaunchConversionNoticeGuardTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2027-03-25T00:00:00Z"), ZoneOffset.UTC);
  private static final Instant NOW = CLOCK.instant();
  private static final Instant EFFECTIVE_AT = Instant.parse("2027-04-20T01:00:00Z");
  private static final long SUBSCRIPTION_ID = 10L;
  private static final long OFFICE_ID = 5L;
  private static final String NOTICE_JOB = "billing-launch-renewal-consent-notice";

  private final SubscriptionRepository subscriptionRepository = mock(SubscriptionRepository.class);
  private final BillingInvoiceRepository invoiceRepository = mock(BillingInvoiceRepository.class);
  private final BillingCustomerRepository customerRepository =
      mock(BillingCustomerRepository.class);
  private final SubscriptionCancellationRepository cancellationRepository =
      mock(SubscriptionCancellationRepository.class);
  private final PriceChangeNoticeRepository priceChangeNotices =
      mock(PriceChangeNoticeRepository.class);
  private final InvoiceIssuer invoiceIssuer = mock(InvoiceIssuer.class);
  private final ConsentChecker consentChecker = mock(ConsentChecker.class);
  private final BillingChargeService chargeService = mock(BillingChargeService.class);
  private final SystemJobRunService jobRunService = mock(SystemJobRunService.class);
  private final TransactionTemplate transactionTemplate = mock(TransactionTemplate.class);
  private final AdvisoryLock advisoryLock = mock(AdvisoryLock.class);
  private final BillingNoticeDispatcher noticeDispatcher = mock(BillingNoticeDispatcher.class);
  private final PromotionService promotions = mock(PromotionService.class);

  private static LiveChargingGuard guard(
      boolean chargingStarted, boolean publicOpen, List<Long> testOfficeIds) {
    BillingProperties properties =
        new BillingProperties(
            1000, Duration.ofMinutes(15), chargingStarted, "", "", java.util.List.of());
    return new LiveChargingGuard(
        properties, "", "live_sk_example", CLOCK, publicOpen, testOfficeIds);
  }

  private BillingJobService jobService(LiveChargingGuard guard, boolean noticeEnabled) {
    return new BillingJobService(
        subscriptionRepository,
        invoiceRepository,
        customerRepository,
        cancellationRepository,
        priceChangeNotices,
        invoiceIssuer,
        consentChecker,
        mock(ConsentWithdrawals.class),
        chargeService,
        jobRunService,
        advisoryLock,
        transactionTemplate,
        mock(AuthSuspensionService.class),
        noticeDispatcher,
        mock(BillingReconciliationService.class),
        guard,
        mock(LateApprovalRefunds.class),
        promotions,
        mock(RefundProcessingService.class),
        mock(RefundSubscriptionEndService.class),
        mock(InternalTestOffices.class),
        noticeEnabled);
  }

  private void arrangeOneEligibleNotice() {
    Subscription subscription = mock(Subscription.class);
    when(subscription.getStatus()).thenReturn(SubscriptionStatus.ACTIVE);
    when(subscription.getCurrentPeriodEnd()).thenReturn(EFFECTIVE_AT);
    when(subscriptionRepository.findById(SUBSCRIPTION_ID)).thenReturn(Optional.of(subscription));
    when(invoiceIssuer.launchRenewalNotices(any(), any()))
        .thenReturn(
            List.of(new LaunchRenewalNotice(SUBSCRIPTION_ID, OFFICE_ID, EFFECTIVE_AT, 39_000L)));
    when(invoiceIssuer.launchRenewalConsentMissing(OFFICE_ID, EFFECTIVE_AT)).thenReturn(true);
    doAnswer(
            invocation -> {
              Consumer<Object> work = invocation.getArgument(0);
              work.accept(null);
              return null;
            })
        .when(transactionTemplate)
        .executeWithoutResult(any());
  }

  private boolean noticeScheduled() {
    ArgumentCaptor<Runnable> work = ArgumentCaptor.forClass(Runnable.class);
    try {
      verify(jobRunService)
          .runOnce(
              eq(NOTICE_JOB),
              eq(OFFICE_ID),
              eq("launch-renewal-consent-notice:" + SUBSCRIPTION_ID + ":" + EFFECTIVE_AT),
              any(),
              work.capture());
    } catch (AssertionError e) {
      return false;
    }
    work.getValue().run();
    verify(noticeDispatcher).launchRenewalConsent(OFFICE_ID, EFFECTIVE_AT, 39_000L, null);
    return true;
  }

  @BeforeEach
  void noOfficeIsStopped() {
    when(invoiceIssuer.stoppedByUnapprovedOffice(any(Instant.class)))
        .thenReturn(new StoppedSubscriptions(Set.of(), Set.of()));
  }

  @ParameterizedTest
  @CsvSource({
    "CLOSED,false,false",
    "TEST_ONLY,false,false",
    "OPEN,false,true",
    "CLOSED,true,true",
    "TEST_ONLY,true,true",
    "OPEN,true,true",
  })
  void noticeFollowsTheFlagAndTheChargeGateWhenTheFlagIsOff(
      String gate, boolean noticeEnabled, boolean expectNotice) {
    LiveChargingGuard guard =
        switch (gate) {
          case "CLOSED" -> guard(false, false, List.of());
          case "TEST_ONLY" -> guard(true, false, List.of(4L));
          default -> guard(true, true, List.of());
        };
    arrangeOneEligibleNotice();

    jobService(guard, noticeEnabled).runLaunchRenewalNotices(NOW);

    assertThat(noticeScheduled()).isEqualTo(expectNotice);
  }

  @Test
  void aTestOfficeListDoesNotLimitTheNoticeOnceTheFlagIsOn() {
    arrangeOneEligibleNotice();

    jobService(guard(true, false, List.of(4L)), true).runLaunchRenewalNotices(NOW);

    assertThat(noticeScheduled()).isTrue();
  }

  @Test
  void aTestOfficeListStillLimitsTheNoticeWhileTheFlagIsOff() {
    arrangeOneEligibleNotice();

    jobService(guard(true, true, List.of(4L)), false).runLaunchRenewalNotices(NOW);

    assertThat(noticeScheduled()).isFalse();
  }

  @ParameterizedTest
  @CsvSource({"false", "true"})
  void chargeJobsStayClosedWhilePublicBillingIsOffRegardlessOfTheNoticeFlag(boolean noticeEnabled) {
    BillingJobService service = jobService(guard(true, false, List.of(4L)), noticeEnabled);

    service.runFirstCharges(NOW);
    service.runRenewals(NOW);
    service.runRetries(NOW);
    service.runDelinquency(NOW);
    service.runPrePaymentExpiry(NOW);

    assertThat(service.rerunWork("billing-first-charge", "first:4:100", NOW)).isEmpty();
    assertThat(service.rerunWork("billing-renewal", "renewal:4:100", NOW)).isEmpty();
    assertThat(service.rerunWork("billing-retry", "retry:4:100", NOW)).isEmpty();
    verifyNoInteractions(
        subscriptionRepository,
        invoiceRepository,
        customerRepository,
        cancellationRepository,
        chargeService,
        jobRunService,
        transactionTemplate,
        advisoryLock,
        noticeDispatcher);
  }

  @Test
  void theNoticePathReadsOnlyTheMaskedCardAndNeverTouchesInvoicesOrCharges() {
    arrangeOneEligibleNotice();

    jobService(guard(false, false, List.of()), true).runLaunchRenewalNotices(NOW);

    assertThat(noticeScheduled()).isTrue();
    verifyNoInteractions(invoiceRepository, chargeService, consentChecker, promotions);
    verify(customerRepository)
        .findRegisteredCardLast4(OFFICE_ID, BillingCustomer.LAST_FOUR_TRUSTED_SINCE);
    verifyNoMoreInteractions(customerRepository);
    verify(invoiceIssuer).launchRenewalNotices(any(), any());
    verify(invoiceIssuer).renewalStoppedByLateFirstPayment(SUBSCRIPTION_ID);
    verify(invoiceIssuer).launchRenewalConsentMissing(OFFICE_ID, EFFECTIVE_AT);
    verify(subscriptionRepository).findById(SUBSCRIPTION_ID);
    verify(subscriptionRepository, never()).save(any());
    verifyNoMoreInteractions(invoiceIssuer);
  }

  @Test
  void aSubscriptionWhoseRenewalIsStoppedIsNotNoticedEvenWithTheFlagOn() {
    arrangeOneEligibleNotice();
    when(invoiceIssuer.renewalStoppedByLateFirstPayment(SUBSCRIPTION_ID)).thenReturn(true);

    jobService(guard(false, false, List.of()), true).runLaunchRenewalNotices(NOW);

    verify(invoiceIssuer).launchRenewalNotices(any(), any());
    verify(invoiceIssuer).renewalStoppedByLateFirstPayment(SUBSCRIPTION_ID);
    verifyNoInteractions(jobRunService, noticeDispatcher, transactionTemplate);
  }

  @Test
  void aCancelledSubscriptionOrAnAlreadyConsentedOneIsNotNoticedEvenWithTheFlagOn() {
    arrangeOneEligibleNotice();
    when(invoiceIssuer.launchRenewalConsentMissing(anyLong(), any())).thenReturn(false);
    jobService(guard(false, false, List.of()), true).runLaunchRenewalNotices(NOW);
    assertThat(noticeScheduled()).isFalse();

    when(invoiceIssuer.launchRenewalConsentMissing(anyLong(), any())).thenReturn(true);
    when(cancellationRepository.findFirstBySubscriptionIdAndRevokedAtIsNullOrderByIdDesc(
            SUBSCRIPTION_ID))
        .thenReturn(Optional.of(mock(SubscriptionCancellation.class)));
    jobService(guard(false, false, List.of()), true).runLaunchRenewalNotices(NOW);
    assertThat(noticeScheduled()).isFalse();
    verify(noticeDispatcher, never()).launchRenewalConsent(anyLong(), any(), anyLong(), any());
    verify(jobRunService, never()).runOnce(anyString(), anyLong(), anyString(), any(), any());
  }
}
