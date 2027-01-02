package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingChargeAttemptRepository;
import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.PriceScheduleRow;
import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.repository.PriceChangeNoticeRepository;
import com.sairo.be.domain.billing.repository.SubscriptionCancellationRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.repository.UnapprovedOfficeCharges.StoppedSubscriptions;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.PaymentSendLock;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.global.support.TokenGenerator;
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
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class BlockedChargingTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-11-16T00:00:00Z"), ZoneOffset.UTC);
  private static final Instant NOW = CLOCK.instant();

  private final SubscriptionRepository subscriptionRepository = mock(SubscriptionRepository.class);
  private final BillingInvoiceRepository invoiceRepository = mock(BillingInvoiceRepository.class);
  private final BillingCustomerRepository customerRepository =
      mock(BillingCustomerRepository.class);
  private final BillingChargeAttemptRepository attemptRepository =
      mock(BillingChargeAttemptRepository.class);
  private final SubscriptionCancellationRepository cancellationRepository =
      mock(SubscriptionCancellationRepository.class);
  private final PriceChangeNoticeRepository noticeRepository =
      mock(PriceChangeNoticeRepository.class);
  private final BillingQueryRepository queryRepository = mock(BillingQueryRepository.class);
  private final PaymentGatewayRouter gateway = mock(PaymentGatewayRouter.class);
  private final SystemJobRunService jobRunService = mock(SystemJobRunService.class);
  private final TransactionTemplate transactionTemplate = mock(TransactionTemplate.class);
  private final AdvisoryLock advisoryLock = mock(AdvisoryLock.class);
  private final BillingChargeService chargeService = mock(BillingChargeService.class);
  private final InvoiceIssuer invoiceIssuer = mock(InvoiceIssuer.class);
  private final ConsentChecker consentChecker = mock(ConsentChecker.class);
  private final BillingNoticeDispatcher notices = mock(BillingNoticeDispatcher.class);

  private static BillingProperties properties(boolean started) {
    return new BillingProperties(
        1000, Duration.ofMinutes(15), started, "", "", java.util.List.of());
  }

  private static LiveChargingGuard liveGuard(boolean started) {
    return new LiveChargingGuard(
        properties(started), "", "live_sk_example", CLOCK, true, List.of());
  }

  private BillingJobService jobService(LiveChargingGuard guard) {
    return new BillingJobService(
        subscriptionRepository,
        invoiceRepository,
        customerRepository,
        cancellationRepository,
        noticeRepository,
        invoiceIssuer,
        consentChecker,
        mock(ConsentWithdrawals.class),
        chargeService,
        jobRunService,
        advisoryLock,
        transactionTemplate,
        mock(AuthSuspensionService.class),
        notices,
        mock(BillingReconciliationService.class),
        guard,
        mock(LateApprovalRefunds.class),
        mock(PromotionService.class),
        mock(RefundProcessingService.class),
        mock(RefundSubscriptionEndService.class),
        mock(InternalTestOffices.class));
  }

  private void assertNoRepositoryOrGatewayUse() {
    verifyNoInteractions(
        subscriptionRepository,
        invoiceRepository,
        customerRepository,
        cancellationRepository,
        noticeRepository,
        attemptRepository,
        queryRepository,
        gateway,
        jobRunService,
        chargeService,
        transactionTemplate,
        advisoryLock);
  }

  @BeforeEach
  void noOfficeIsStopped() {
    when(invoiceIssuer.stoppedByUnapprovedOffice(any(Instant.class)))
        .thenReturn(new StoppedSubscriptions(Set.of(), Set.of()));
  }

  @Test
  void scheduledChargeJobsDoNothingWhileBlocked() {
    BillingJobService service = jobService(liveGuard(false));

    service.runFirstCharges(NOW);
    service.runRenewals(NOW);
    service.runRetries(NOW);
    service.runDelinquency(NOW);
    service.runPrePaymentExpiry(NOW);

    assertNoRepositoryOrGatewayUse();
  }

  @Test
  void delinquencyAndPrePaymentExpiryQueryTargetsOnceSwitchIsOn() {
    BillingJobService service = jobService(liveGuard(true));

    service.runDelinquency(NOW);
    service.runPrePaymentExpiry(NOW);

    verify(subscriptionRepository)
        .findByStatusIn(
            java.util.List.of(
                SubscriptionStatus.PAST_DUE_GRACE, SubscriptionStatus.PAST_DUE_RESTRICTED));
    verify(subscriptionRepository)
        .findByStatusAndPrePaymentSinceLessThanEqual(
            SubscriptionStatus.PRE_PAYMENT, NOW.minus(BillingPeriods.PRE_PAYMENT_LIMIT));
  }

  @Test
  void scheduledChargeJobsStayClosedWhileOnlyTestOfficesAreOpen() {
    LiveChargingGuard guard =
        new LiveChargingGuard(properties(true), "", "live_sk_example", CLOCK, false, List.of(4L));
    BillingJobService service = jobService(guard);

    service.runFirstCharges(NOW);
    service.runRenewals(NOW);
    service.runRetries(NOW);
    service.runDelinquency(NOW);
    service.runPrePaymentExpiry(NOW);
    service.runLaunchRenewalNotices(NOW);

    assertThat(service.rerunWork("billing-first-charge", "first:4:100", NOW)).isEmpty();
    assertThat(service.rerunWork("billing-renewal", "renewal:4:100", NOW)).isEmpty();
    assertThat(service.rerunWork("billing-retry", "retry:4:100", NOW)).isEmpty();
    assertNoRepositoryOrGatewayUse();
  }

  private Runnable selectDelinquencyJob(int days, LiveBillingOpenings openings, Instant current) {
    Instant since = NOW.minus(Duration.ofDays(days));
    Subscription candidate = mock(Subscription.class);
    when(candidate.getId()).thenReturn(7L);
    when(candidate.getOfficeId()).thenReturn(4L);
    when(candidate.getPastDueSince()).thenReturn(since);
    when(candidate.getStatus()).thenReturn(SubscriptionStatus.PAST_DUE_GRACE);
    when(subscriptionRepository.findByStatusIn(any())).thenReturn(List.of(candidate));
    when(openings.anyOpen()).thenReturn(true);
    when(openings.isOpen(4L)).thenReturn(true);
    LiveChargingGuard guard =
        new LiveChargingGuard(
            properties(true), "", "live_sk_example", CLOCK, false, List.of(), openings);
    jobService(guard).runDelinquency(NOW);
    ArgumentCaptor<Runnable> work = ArgumentCaptor.forClass(Runnable.class);
    verify(jobRunService).runOnce(anyString(), eq(4L), anyString(), eq(since), work.capture());

    Subscription locked = Subscription.startPrePayment(4L, null, since);
    locked.startPastDue(current);
    when(subscriptionRepository.findById(7L)).thenReturn(Optional.of(locked));
    doAnswer(
            invocation -> {
              Consumer<TransactionStatus> action = invocation.getArgument(0);
              action.accept(null);
              return null;
            })
        .when(transactionTemplate)
        .executeWithoutResult(any());
    return work.getValue();
  }

  @ParameterizedTest
  @ValueSource(ints = {8, 30})
  void 연체_후보_선별_뒤_개방이_닫히면_재실행할_수_있게_실패하고_청구서와_구독을_보존한다(int days) {
    LiveBillingOpenings openings = mock(LiveBillingOpenings.class);
    Runnable work = selectDelinquencyJob(days, openings, NOW.minus(Duration.ofDays(days)));
    when(openings.isOpen(4L)).thenReturn(false);

    assertThatThrownBy(work::run)
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.FEATURE_NOT_OPEN);
    var order = inOrder(advisoryLock, openings);
    order.verify(advisoryLock).lockForTransaction("billing:subscription:7");
    order.verify(advisoryLock).lockSharedForTransaction(LiveBillingOpenings.LOCK_PREFIX + 4L);
    order.verify(openings).isOpen(4L);
    verify(subscriptionRepository, never()).save(any());
    verifyNoInteractions(invoiceRepository, notices, chargeService, gateway);
  }

  @ParameterizedTest
  @ValueSource(ints = {8, 30})
  void 연체_후보_선별_뒤_새_연체가_시작되면_이전_작업이_제한하거나_종료하지_않는다(int days) {
    Runnable work = selectDelinquencyJob(days, mock(LiveBillingOpenings.class), NOW);

    work.run();

    verify(subscriptionRepository, never()).save(any());
    verifyNoInteractions(invoiceRepository, notices, chargeService, gateway);
  }

  @Test
  void rerunWorkIsEmptyWhileBlocked() {
    BillingJobService service = jobService(liveGuard(false));

    assertThat(service.rerunWork("billing-renewal", "renewal:1:100", NOW)).isEmpty();
    assertNoRepositoryOrGatewayUse();
  }

  @Test
  void isolatedRenewalsAndOperatorRerunsOnlySelectTheAllowedOffice() {
    LiveChargingGuard guard =
        new LiveChargingGuard(properties(true), "", "live_sk_example", CLOCK, true, List.of(4L));
    BillingJobService service = jobService(guard);
    Subscription allowed = mock(Subscription.class);
    Subscription outside = mock(Subscription.class);
    Subscription secondOutside = mock(Subscription.class);
    when(allowed.getOfficeId()).thenReturn(4L);
    when(allowed.getCurrentPeriodEnd()).thenReturn(NOW);
    when(outside.getOfficeId()).thenReturn(5L);
    when(secondOutside.getOfficeId()).thenReturn(6L);
    when(subscriptionRepository.findByStatusAndCurrentPeriodEndLessThanEqual(
            SubscriptionStatus.ACTIVE, NOW))
        .thenReturn(List.of(outside, allowed, secondOutside));

    service.runRenewals(NOW);

    verify(jobRunService)
        .runOnce(eq("billing-renewal"), eq(4L), anyString(), eq(NOW), any(Runnable.class));
    verifyNoMoreInteractions(jobRunService);
    when(subscriptionRepository.findById(5L)).thenReturn(Optional.of(outside));
    assertThat(service.rerunWork("billing-renewal", "renewal:5:100", NOW)).isEmpty();
  }

  @Test
  void scheduledChargeJobsQueryTargetsOnceSwitchIsOn() {
    BillingJobService service = jobService(liveGuard(true));

    service.runFirstCharges(NOW);

    verify(subscriptionRepository)
        .findByStatusAndFirstBillingScheduledAtLessThanEqual(SubscriptionStatus.TRIAL, NOW);
  }

  @Test
  void chargeThrowsBeforeTouchingGatewayWhileBlocked() {
    BillingChargeService service =
        new BillingChargeService(
            invoiceRepository,
            attemptRepository,
            subscriptionRepository,
            customerRepository,
            queryRepository,
            mock(BillingContextService.class),
            consentChecker,
            gateway,
            mock(TextCipher.class),
            mock(TokenGenerator.class),
            advisoryLock,
            mock(SubscriptionTransitions.class),
            transactionTemplate,
            mock(BillingNoticeDispatcher.class),
            liveGuard(false),
            mock(LateApprovalRefunds.class),
            mock(LaunchPaidPromotionBenefits.class),
            mock(InternalTestOffices.class),
            mock(PaymentSendLock.class),
            mock(HeldChargeOrders.class),
            CLOCK);

    assertThatThrownBy(() -> service.charge(1L))
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.INVALID_TRANSITION);
    assertNoRepositoryOrGatewayUse();
  }

  @Test
  void directPaymentsThrowWhileBlocked() {
    DirectPaymentService service =
        new DirectPaymentService(
            mock(BillingContextService.class),
            mock(ResubscriptionAccess.class),
            subscriptionRepository,
            invoiceRepository,
            customerRepository,
            queryRepository,
            invoiceIssuer,
            consentChecker,
            chargeService,
            mock(HeldChargeOrders.class),
            liveGuard(false),
            advisoryLock,
            transactionTemplate,
            CLOCK);
    StaffPrincipal principal = mock(StaffPrincipal.class);

    assertThatThrownBy(() -> service.firstPayment(principal, null))
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.INVALID_TRANSITION);
    assertThatThrownBy(() -> service.retryPayment(principal))
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.INVALID_TRANSITION);
    assertNoRepositoryOrGatewayUse();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void pricingProvisionalFlagMatchesChargingSwitch(boolean started) {
    BillingProperties properties = properties(started);
    when(queryRepository.findStandardPriceAt(NOW))
        .thenReturn(Optional.of(new PriceScheduleRow(1L, "v1", 1000L, 100L, 50L, NOW, "STANDARD")));
    PublicPricingService service =
        new PublicPricingService(
            queryRepository,
            mock(TermsCatalogService.class),
            mock(RequestRateLimiter.class),
            properties,
            CLOCK,
            mock(LaunchOfferService.class),
            true);
    LiveChargingGuard guard = new LiveChargingGuard(properties, "live_sk_example", CLOCK);

    assertThat(service.currentPricing("127.0.0.1").provisionalPrice()).isEqualTo(!started);
    assertThat(guard.canCharge()).isEqualTo(started);
  }

  @Test
  void publicPricingDoesNotExposeLegacyPricesWhenPublicLegacyPricingIsDisabled() {
    PublicPricingService service =
        new PublicPricingService(
            queryRepository,
            mock(TermsCatalogService.class),
            mock(RequestRateLimiter.class),
            properties(false),
            CLOCK,
            mock(LaunchOfferService.class),
            false);

    assertThatThrownBy(() -> service.currentPricing("127.0.0.1"))
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.PRICE_SCHEDULE_NOT_PUBLISHED);
    verifyNoInteractions(queryRepository);
  }
}
