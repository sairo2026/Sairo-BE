package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.entity.BillingCustomer;
import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.PriceChangeNoticeRepository;
import com.sairo.be.domain.billing.repository.SubscriptionCancellationRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.repository.UnapprovedOfficeCharges.StoppedSubscriptions;
import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class ChargeJobRoutingFailureTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2027-07-02T00:00:00Z"), ZoneOffset.UTC);
  private static final Instant NOW = CLOCK.instant();
  private static final Instant PERIOD_END = NOW.minus(Duration.ofMinutes(5));

  private final SubscriptionRepository subscriptionRepository = mock(SubscriptionRepository.class);
  private final BillingInvoiceRepository invoiceRepository = mock(BillingInvoiceRepository.class);
  private final BillingCustomerRepository customerRepository =
      mock(BillingCustomerRepository.class);
  private final SubscriptionCancellationRepository cancellationRepository =
      mock(SubscriptionCancellationRepository.class);
  private final PriceChangeNoticeRepository noticeRepository =
      mock(PriceChangeNoticeRepository.class);
  private final InvoiceIssuer invoiceIssuer = mock(InvoiceIssuer.class);
  private final BillingChargeService chargeService = mock(BillingChargeService.class);
  private final SystemJobRunService jobRunService = mock(SystemJobRunService.class);
  private final TransactionTemplate transactionTemplate = mock(TransactionTemplate.class);
  private final BillingNoticeDispatcher noticeDispatcher = mock(BillingNoticeDispatcher.class);
  private final Subscription subscription = mock(Subscription.class);
  private final List<RuntimeException> jobFailures = new ArrayList<>();

  @BeforeEach
  void noOfficeIsStopped() {
    when(invoiceIssuer.stoppedByUnapprovedOffice(any(Instant.class)))
        .thenReturn(new StoppedSubscriptions(Set.of(), Set.of()));
  }

  @BeforeEach
  void setUp() {
    when(transactionTemplate.execute(any()))
        .thenAnswer(call -> call.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    when(jobRunService.runOnce(anyString(), any(), anyString(), any(), any()))
        .thenAnswer(
            call -> {
              try {
                call.<Runnable>getArgument(4).run();
                return true;
              } catch (RuntimeException e) {
                jobFailures.add(e);
                return false;
              }
            });
    when(subscription.getId()).thenReturn(1L);
    when(subscription.getOfficeId()).thenReturn(10L);
    when(subscription.getStatus()).thenReturn(SubscriptionStatus.ACTIVE);
    when(subscription.getCurrentPeriodEnd()).thenReturn(PERIOD_END);
    when(subscription.getCycleAnchorAt()).thenReturn(PERIOD_END.minus(Duration.ofDays(30)));
    when(subscriptionRepository.findByStatusAndCurrentPeriodEndLessThanEqual(
            SubscriptionStatus.ACTIVE, NOW))
        .thenReturn(List.of(subscription));
    when(subscriptionRepository.findById(1L)).thenReturn(Optional.of(subscription));
    when(cancellationRepository.findFirstBySubscriptionIdAndRevokedAtIsNullOrderByIdDesc(1L))
        .thenReturn(Optional.empty());
    when(invoiceRepository.findBySubscriptionIdAndBillingPeriodStart(1L, PERIOD_END))
        .thenReturn(Optional.empty());
    when(noticeRepository.findBySubscriptionIdAndAppliesFromPeriodStart(1L, PERIOD_END))
        .thenReturn(Optional.empty());
    BillingCustomer customer = mock(BillingCustomer.class);
    when(customer.hasBillingKey()).thenReturn(true);
    when(customerRepository.findByOfficeId(10L)).thenReturn(Optional.of(customer));
    BillingInvoice invoice = mock(BillingInvoice.class);
    when(invoice.getId()).thenReturn(100L);
    when(invoiceIssuer.issue(eq(subscription), eq(PERIOD_END), any(), eq(PERIOD_END)))
        .thenReturn(Optional.of(invoice));
  }

  private BillingJobService jobService() {
    return new BillingJobService(
        subscriptionRepository,
        invoiceRepository,
        customerRepository,
        cancellationRepository,
        noticeRepository,
        invoiceIssuer,
        mock(ConsentChecker.class),
        mock(ConsentWithdrawals.class),
        chargeService,
        jobRunService,
        mock(AdvisoryLock.class),
        transactionTemplate,
        mock(AuthSuspensionService.class),
        noticeDispatcher,
        mock(BillingReconciliationService.class),
        new LiveChargingGuard(
            new BillingProperties(1000, Duration.ofMinutes(15), true, "", "", java.util.List.of()),
            "",
            CLOCK),
        mock(LateApprovalRefunds.class),
        mock(PromotionService.class),
        mock(RefundProcessingService.class),
        mock(RefundSubscriptionEndService.class),
        mock(InternalTestOffices.class));
  }

  @Test
  void 결제_시스템_설정_문제로_청구하지_못한_갱신은_작업_실패로_남기고_구독을_미납으로_넘기지_않는다() {
    when(chargeService.chargeScheduledRenewal(100L))
        .thenThrow(new BusinessException(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE));

    BillingJobService.ChargeRunSummary summary = jobService().runRenewals(NOW);

    assertThat(summary).isEqualTo(new BillingJobService.ChargeRunSummary(0, 0, 0, 1));
    assertThat(jobFailures)
        .singleElement()
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE));
    verify(subscription, never()).startPastDue(any());
    verify(noticeDispatcher, never()).paymentFailed(anyLong(), anyLong(), anyString());
  }

  @Test
  void 청구_직전에_개방이_닫혀_갱신이_막히면_성공으로_남기지_않고_작업_실패로_남긴다() {
    when(chargeService.chargeScheduledRenewal(100L))
        .thenThrow(new BusinessException(ErrorCode.FEATURE_NOT_OPEN));

    BillingJobService.ChargeRunSummary summary = jobService().runRenewals(NOW);

    assertThat(summary).isEqualTo(new BillingJobService.ChargeRunSummary(0, 0, 0, 1));
    assertThat(jobFailures)
        .singleElement()
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FEATURE_NOT_OPEN));
    verify(subscription, never()).startPastDue(any());
  }

  @Test
  void 청구_직전에_카드_재등록이_필요해지면_발행한_청구서로_미납_유예와_재등록_안내를_남긴다() {
    when(chargeService.chargeScheduledRenewal(100L))
        .thenThrow(new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED));
    when(chargeService.requiresNewPaymentMethod(10L)).thenReturn(false, true);
    BillingInvoice issued = mock(BillingInvoice.class);
    when(issued.getAmount()).thenReturn(39_900L);
    when(invoiceRepository.findById(100L)).thenReturn(Optional.of(issued));

    BillingJobService.ChargeRunSummary summary = jobService().runRenewals(NOW);

    assertThat(summary).isEqualTo(new BillingJobService.ChargeRunSummary(0, 1, 0, 0));
    assertThat(jobFailures).isEmpty();
    verify(subscription).startPastDue(NOW);
    verify(noticeDispatcher)
        .paymentFailed(10L, 39_900L, FailureCategories.PAYMENT_METHOD_REREGISTRATION_LABEL);
  }
}
