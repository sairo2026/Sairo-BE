package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.BillingCustomer;
import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.InvoiceStatus;
import com.sairo.be.domain.billing.entity.PriceChangeDecision;
import com.sairo.be.domain.billing.entity.PriceChangeNotice;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionCancellation;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.PriceChangeNoticeRepository;
import com.sairo.be.domain.billing.repository.SubscriptionCancellationRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.repository.UnapprovedOfficeCharges.StoppedSubscriptions;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.TimeRules;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class BillingJobService {

  private static final List<InvoiceStatus> UNPAID =
      List.of(InvoiceStatus.UNBILLED, InvoiceStatus.FAILED);

  /** 청구 배치의 스케줄러 잠금 최대 유지 시간과 같다. 이 시간이 지난 RUNNING 작업은 다른 실행이 아닌 중단된 실행으로 본다. */
  static final Duration STALE_JOB_AFTER = Duration.ofMinutes(30);

  static final List<Integer> TRIAL_ENDING_DAYS = List.of(1, 7, 14, 30);
  static final List<Integer> LAUNCH_TRIAL_ENDING_DAYS = List.of(1, 7, 30);

  private final SubscriptionRepository subscriptionRepository;
  private final BillingInvoiceRepository invoiceRepository;
  private final BillingCustomerRepository customerRepository;
  private final SubscriptionCancellationRepository cancellationRepository;
  private final PriceChangeNoticeRepository noticeRepository;
  private final InvoiceIssuer invoiceIssuer;
  private final ConsentChecker consentChecker;
  private final ConsentWithdrawals consentWithdrawals;
  private final BillingChargeService chargeService;
  private final SystemJobRunService jobRunService;
  private final AdvisoryLock advisoryLock;
  private final TransactionTemplate transactionTemplate;
  private final AuthSuspensionService authSuspensionService;
  private final BillingNoticeDispatcher noticeDispatcher;
  private final BillingReconciliationService reconciliationService;
  private final LiveChargingGuard liveChargingGuard;
  private final LateApprovalRefunds lateApprovalRefunds;
  private final PromotionService promotions;
  private final RefundProcessingService refundProcessing;
  private final RefundSubscriptionEndService refundSubscriptionEnds;
  private final InternalTestOffices internalTestOffices;
  private final boolean launchConversionNoticeEnabled;

  public BillingJobService(
      SubscriptionRepository subscriptionRepository,
      BillingInvoiceRepository invoiceRepository,
      BillingCustomerRepository customerRepository,
      SubscriptionCancellationRepository cancellationRepository,
      PriceChangeNoticeRepository noticeRepository,
      InvoiceIssuer invoiceIssuer,
      ConsentChecker consentChecker,
      ConsentWithdrawals consentWithdrawals,
      BillingChargeService chargeService,
      SystemJobRunService jobRunService,
      AdvisoryLock advisoryLock,
      TransactionTemplate transactionTemplate,
      AuthSuspensionService authSuspensionService,
      BillingNoticeDispatcher noticeDispatcher,
      BillingReconciliationService reconciliationService,
      LiveChargingGuard liveChargingGuard,
      LateApprovalRefunds lateApprovalRefunds,
      PromotionService promotions,
      RefundProcessingService refundProcessing,
      RefundSubscriptionEndService refundSubscriptionEnds,
      InternalTestOffices internalTestOffices) {
    this(
        subscriptionRepository,
        invoiceRepository,
        customerRepository,
        cancellationRepository,
        noticeRepository,
        invoiceIssuer,
        consentChecker,
        consentWithdrawals,
        chargeService,
        jobRunService,
        advisoryLock,
        transactionTemplate,
        authSuspensionService,
        noticeDispatcher,
        reconciliationService,
        liveChargingGuard,
        lateApprovalRefunds,
        promotions,
        refundProcessing,
        refundSubscriptionEnds,
        internalTestOffices,
        false);
  }

  @Autowired
  public BillingJobService(
      SubscriptionRepository subscriptionRepository,
      BillingInvoiceRepository invoiceRepository,
      BillingCustomerRepository customerRepository,
      SubscriptionCancellationRepository cancellationRepository,
      PriceChangeNoticeRepository noticeRepository,
      InvoiceIssuer invoiceIssuer,
      ConsentChecker consentChecker,
      ConsentWithdrawals consentWithdrawals,
      BillingChargeService chargeService,
      SystemJobRunService jobRunService,
      AdvisoryLock advisoryLock,
      TransactionTemplate transactionTemplate,
      AuthSuspensionService authSuspensionService,
      BillingNoticeDispatcher noticeDispatcher,
      BillingReconciliationService reconciliationService,
      LiveChargingGuard liveChargingGuard,
      LateApprovalRefunds lateApprovalRefunds,
      PromotionService promotions,
      RefundProcessingService refundProcessing,
      RefundSubscriptionEndService refundSubscriptionEnds,
      InternalTestOffices internalTestOffices,
      @Value("${sairo.billing.launch-conversion-notice-enabled:false}")
          boolean launchConversionNoticeEnabled) {
    this.launchConversionNoticeEnabled = launchConversionNoticeEnabled;
    this.subscriptionRepository = subscriptionRepository;
    this.invoiceRepository = invoiceRepository;
    this.customerRepository = customerRepository;
    this.cancellationRepository = cancellationRepository;
    this.noticeRepository = noticeRepository;
    this.invoiceIssuer = invoiceIssuer;
    this.consentChecker = consentChecker;
    this.consentWithdrawals = consentWithdrawals;
    this.chargeService = chargeService;
    this.jobRunService = jobRunService;
    this.advisoryLock = advisoryLock;
    this.transactionTemplate = transactionTemplate;
    this.authSuspensionService = authSuspensionService;
    this.noticeDispatcher = noticeDispatcher;
    this.reconciliationService = reconciliationService;
    this.liveChargingGuard = liveChargingGuard;
    this.lateApprovalRefunds = lateApprovalRefunds;
    this.promotions = promotions;
    this.refundProcessing = refundProcessing;
    this.refundSubscriptionEnds = refundSubscriptionEnds;
    this.internalTestOffices = internalTestOffices;
  }

  public void runAll(Instant now) {
    recoverInterruptedCharges(now);
    revokeCancellationsBeforeRestart(now);
    runRefundSubscriptionEnds();
    promotions.runDue(now);
    runTrialEndingNotices(now);
    try {
      runLaunchRenewalNotices(now);
    } catch (RuntimeException e) {
      log.warn("최초 정상 요금 고지 대상을 조회하지 못했습니다.", e);
    }
    StoppedSubscriptions stopped = invoiceIssuer.stoppedByUnapprovedOffice(now);
    runFirstCharges(now, stopped.withoutCancellation());
    runRenewals(now, stopped.withoutCancellation());
    runRetries(now, stopped.all());
    runDelinquency(now, stopped.all());
    runPrePaymentExpiry(now, stopped.all());
    runReconciliation();
    runRefundVerification();
    runLateApprovalRefundSweep();
    authSuspensionService.settleRevokedOffices();
    runDailyReconciliation(now);
  }

  private void revokeCancellationsBeforeRestart(Instant now) {
    try {
      int revoked = invoiceIssuer.revokeCancellationsBeforeRestart(now);
      if (revoked > 0) {
        log.warn("다시 시작한 구독에 남은 옛 해지를 무효로 바꿨습니다. count={}", revoked);
      }
    } catch (RuntimeException e) {
      log.warn("다시 시작한 구독의 옛 해지를 정리하지 못했습니다.", e);
    }
  }

  /** 전액 환불이 끝난 출시 프로모션 첫 결제 건을 같은 규칙으로 닫는다. 실패해도 청구 주기는 이어간다. */
  void runRefundSubscriptionEnds() {
    try {
      int ended = refundSubscriptionEnds.sweep();
      if (ended > 0) {
        log.warn("전액 환불된 출시 프로모션 구독을 종료했습니다. count={}", ended);
      }
    } catch (RuntimeException e) {
      log.warn("전액 환불 구독 종료 점검에 실패했습니다.", e);
    }
  }

  /**
   * 프로세스 중단으로 멈춘 청구를 회수한다. 오래된 처리 중 청구서를 확인 중으로 바꿔 결제 결과 확인이 토스 조회로 확정하게 하고, 시작한 뒤 {@link
   * #STALE_JOB_AFTER}가 지나도록 끝나지 않은 청구 작업을 실패로 되돌려 같은 키로 다시 시작하게 한다. 다시 시작한 작업은 확인 중인 청구서를 보면 새 주문을
   * 만들지 않는다.
   */
  void recoverInterruptedCharges(Instant now) {
    try {
      int recovered = chargeService.recoverStaleProcessing(now);
      int reclaimed =
          jobRunService.reclaimStale(RERUNNABLE_CHARGE_JOBS, now.minus(STALE_JOB_AFTER));
      if (recovered > 0 || reclaimed > 0) {
        log.warn("중단된 청구를 회수했습니다. invoices={} jobs={}", recovered, reclaimed);
      }
    } catch (RuntimeException e) {
      log.warn("중단된 청구 회수에 실패했습니다.", e);
    }
  }

  /**
   * 무료 종료 30·14·7·1일 전 안내다. 지금 지난 가장 가까운 기준 하나만 보내고, 같은 구독·종료 시각·기준일은 system_job_run 키로 한 번만 보낸다.
   * 해지를 예약한 구독에는 보내지 않는다.
   */
  public void runTrialEndingNotices(Instant now) {
    Instant until = now.plus(Duration.ofDays(TRIAL_ENDING_DAYS.getLast()));
    Set<Long> testOffices = internalTestOffices.ids();
    for (Subscription subscription :
        subscriptionRepository.findByStatusAndTrialEndsAtGreaterThanAndTrialEndsAtLessThanEqual(
            SubscriptionStatus.TRIAL, now, until)) {
      if (testOffices.contains(subscription.getOfficeId())) {
        continue;
      }
      boolean launchTrial = promotions.preventsAutomaticCharge(subscription.getId());
      if (!launchTrial
          && !(liveChargingGuard.canRunScheduledCharges()
              && liveChargingGuard.officeAllowedForScheduledFirstCharge(
                  subscription.getOfficeId()))) {
        continue;
      }
      Instant endsAt = subscription.getTrialEndsAt();
      Duration remaining = Duration.between(now, endsAt);
      Integer days =
          (launchTrial ? LAUNCH_TRIAL_ENDING_DAYS : TRIAL_ENDING_DAYS)
              .stream()
                  .filter(day -> remaining.compareTo(Duration.ofDays(day)) <= 0)
                  .findFirst()
                  .orElse(null);
      if (days == null) {
        continue;
      }
      jobRunService.runOnce(
          "billing-trial-ending-notice",
          subscription.getOfficeId(),
          "trial-ending-notice:"
              + subscription.getId()
              + ":"
              + endsAt.getEpochSecond()
              + ":D"
              + days,
          endsAt.minus(Duration.ofDays(days)),
          () -> trialEndingNotice(subscription.getId(), endsAt, days, launchTrial));
    }
  }

  private void trialEndingNotice(
      Long subscriptionId, Instant endsAt, int days, boolean launchTrial) {
    transactionTemplate.executeWithoutResult(
        status -> {
          Subscription subscription = lockedSubscription(subscriptionId);
          if (subscription.getStatus() != SubscriptionStatus.TRIAL
              || !endsAt.equals(subscription.getTrialEndsAt())
              || cancellationRepository
                  .findFirstBySubscriptionIdAndRevokedAtIsNullOrderByIdDesc(subscriptionId)
                  .isPresent()) {
            return;
          }
          internalTestOffices.requireAutomaticBillingAllowed(subscription.getOfficeId());
          if (launchTrial) {
            noticeDispatcher.launchTrialEnding(subscription.getOfficeId(), endsAt, days + "일");
          } else {
            noticeDispatcher.trialEnding(subscription.getOfficeId(), endsAt, days + "일");
          }
        });
  }

  public void runLaunchRenewalNotices(Instant now) {
    if (!launchConversionNoticeEnabled
        && liveChargingGuard.isBlockedForScheduledRun("launch-renewal-consent-notice")) {
      return;
    }
    Duration consentWindow = Duration.ofDays(LaunchPaidPromotionService.RENEWAL_CONSENT_DAYS);
    Set<Long> testOffices = internalTestOffices.ids();
    for (var target : invoiceIssuer.launchRenewalNotices(now, now.plus(consentWindow))) {
      if ((!launchConversionNoticeEnabled
              && !liveChargingGuard.officeAllowedForScheduledRun(target.officeId()))
          || testOffices.contains(target.officeId())
          || invoiceIssuer.renewalStoppedByLateFirstPayment(target.subscriptionId())) {
        continue;
      }
      try {
        Duration remaining = Duration.between(now, target.effectiveAt());
        int days =
            TRIAL_ENDING_DAYS.stream()
                .filter(day -> remaining.compareTo(Duration.ofDays(day)) <= 0)
                .findFirst()
                .orElseThrow();
        String noticeKey =
            "launch-renewal-consent-notice:" + target.subscriptionId() + ":" + target.effectiveAt();
        if (days != LaunchPaidPromotionService.RENEWAL_CONSENT_DAYS) {
          noticeKey += ":D" + days;
        }
        String occurrenceKey = noticeKey;
        transactionTemplate.executeWithoutResult(
            status -> {
              Subscription subscription = lockedSubscription(target.subscriptionId());
              if (subscription.getStatus() == SubscriptionStatus.ACTIVE
                  && target.effectiveAt().equals(subscription.getCurrentPeriodEnd())
                  && cancellationRepository
                      .findFirstBySubscriptionIdAndRevokedAtIsNullOrderByIdDesc(
                          target.subscriptionId())
                      .isEmpty()
                  && invoiceIssuer.launchRenewalConsentMissing(
                      target.officeId(), target.effectiveAt())) {
                internalTestOffices.requireAutomaticBillingAllowed(target.officeId());
                // 알림과 작업 완료를 같은 트랜잭션에 기록해 재시작 시 중복과 누락을 막는다.
                jobRunService.runOnce(
                    "billing-launch-renewal-consent-notice",
                    target.officeId(),
                    occurrenceKey,
                    target.effectiveAt().minus(Duration.ofDays(days)),
                    () ->
                        noticeDispatcher.launchRenewalConsent(
                            target.officeId(),
                            target.effectiveAt(),
                            target.monthlyAmountWon(),
                            customerRepository
                                .findRegisteredCardLast4(
                                    target.officeId(), BillingCustomer.LAST_FOUR_TRUSTED_SINCE)
                                .orElse(null)));
              }
            });
      } catch (RuntimeException e) {
        log.warn("최초 정상 요금 고지에 실패했습니다. subscriptionId={}", target.subscriptionId(), e);
      }
    }
  }

  public ChargeRunSummary runFirstCharges(Instant now) {
    return runFirstCharges(now, invoiceIssuer.stoppedByUnapprovedOffice(now).withoutCancellation());
  }

  private ChargeRunSummary runFirstCharges(Instant now, Set<Long> stopped) {
    if (liveChargingGuard.isBlockedForScheduledRun("billing-first-charge")) {
      return ChargeRunSummary.NONE;
    }
    ChargeRunTally tally = new ChargeRunTally();
    Set<Long> testOffices = internalTestOffices.ids();
    for (Subscription subscription :
        subscriptionRepository.findByStatusAndFirstBillingScheduledAtLessThanEqual(
            SubscriptionStatus.TRIAL, now)) {
      if (!liveChargingGuard.officeAllowedForScheduledFirstCharge(subscription.getOfficeId())
          || testOffices.contains(subscription.getOfficeId())
          || stopped.contains(subscription.getId())) {
        continue;
      }
      String key =
          "first-charge:"
              + subscription.getId()
              + ":"
              + subscription.getFirstBillingScheduledAt().getEpochSecond();
      jobRunService.runOnce(
          "billing-first-charge",
          subscription.getOfficeId(),
          key,
          subscription.getFirstBillingScheduledAt(),
          tally.counting(() -> firstCharge(subscription.getId(), now)));
    }
    return logged("billing-first-charge", tally.summary());
  }

  public ChargeRunSummary runRenewals(Instant now) {
    return runRenewals(now, invoiceIssuer.stoppedByUnapprovedOffice(now).withoutCancellation());
  }

  private ChargeRunSummary runRenewals(Instant now, Set<Long> stopped) {
    if (liveChargingGuard.isBlockedForScheduledRun("billing-renewal")) {
      return ChargeRunSummary.NONE;
    }
    ChargeRunTally tally = new ChargeRunTally();
    Set<Long> testOffices = internalTestOffices.ids();
    for (Subscription subscription :
        subscriptionRepository.findByStatusAndCurrentPeriodEndLessThanEqual(
            SubscriptionStatus.ACTIVE, now)) {
      if (!liveChargingGuard.officeAllowedForScheduledRun(subscription.getOfficeId())
          || testOffices.contains(subscription.getOfficeId())
          || stopped.contains(subscription.getId())
          || (invoiceIssuer.renewalStoppedByLateFirstPayment(subscription.getId())
              && effectiveCancellation(subscription, now).isEmpty())) {
        continue;
      }
      String key =
          "renewal:"
              + subscription.getId()
              + ":"
              + subscription.getCurrentPeriodEnd().getEpochSecond();
      jobRunService.runOnce(
          "billing-renewal",
          subscription.getOfficeId(),
          key,
          subscription.getCurrentPeriodEnd(),
          tally.counting(() -> renew(subscription.getId(), now)));
    }
    return logged("billing-renewal", tally.summary());
  }

  private static ChargeRunSummary logged(String jobName, ChargeRunSummary summary) {
    if (summary.total() > 0) {
      log.info(
          "청구 작업을 마쳤습니다. job={} chargeSent={} paymentMethodRequired={} notCharged={} failed={}",
          jobName,
          summary.chargeSent(),
          summary.paymentMethodRequired(),
          summary.notCharged(),
          summary.failed());
    }
    return summary;
  }

  public void runRetries(Instant now) {
    runRetries(now, invoiceIssuer.stoppedByUnapprovedOffice(now).all());
  }

  private void runRetries(Instant now, Set<Long> stopped) {
    if (liveChargingGuard.isBlockedForScheduledRun("billing-retry")) {
      return;
    }
    Set<Long> testOffices = internalTestOffices.ids();
    for (BillingInvoice invoice :
        invoiceRepository.findByStatusAndNextRetryAtLessThanEqual(InvoiceStatus.FAILED, now)) {
      if (!liveChargingGuard.officeAllowedForScheduledRun(invoice.getOfficeId())
          || testOffices.contains(invoice.getOfficeId())
          || stopped.contains(invoice.getSubscriptionId())
          || chargeService.awaitsOrderDecision(invoice)) {
        continue;
      }
      String key = "retry:" + invoice.getId() + ":" + invoice.getNextRetryAt().getEpochSecond();
      jobRunService.runOnce(
          "billing-retry",
          invoice.getOfficeId(),
          key,
          invoice.getNextRetryAt(),
          () -> retry(invoice.getId(), invoice.getSubscriptionId(), invoice.getNextRetryAt()));
    }
  }

  /**
   * 청구 차단 중에는 재시도도 멈춰 있어 고객이 미납을 해소할 수 없으므로 제한·종료 전이도 함께 멈춘다. 차단이 풀리면 같은 주기에 재시도가 먼저 실행되고, 기간이 이미
   * 지난 구독은 그 뒤에 전이된다.
   */
  public void runDelinquency(Instant now) {
    runDelinquency(now, invoiceIssuer.stoppedByUnapprovedOffice(now).all());
  }

  private void runDelinquency(Instant now, Set<Long> stopped) {
    if (liveChargingGuard.isBlockedForScheduledRun("billing-delinquency")) {
      return;
    }
    Set<Long> testOffices = internalTestOffices.ids();
    for (Subscription subscription :
        subscriptionRepository.findByStatusIn(
            List.of(SubscriptionStatus.PAST_DUE_GRACE, SubscriptionStatus.PAST_DUE_RESTRICTED))) {
      Instant since = subscription.getPastDueSince();
      if (!liveChargingGuard.officeAllowedForScheduledRun(subscription.getOfficeId())
          || testOffices.contains(subscription.getOfficeId())
          || stopped.contains(subscription.getId())
          || since == null) {
        continue;
      }
      if (!now.isBefore(since.plus(BillingPeriods.PAST_DUE_TERMINATE_AFTER))) {
        jobRunService.runOnce(
            "billing-delinquency-end",
            subscription.getOfficeId(),
            "delinquency-end:" + subscription.getId() + ":" + since.getEpochSecond(),
            since,
            () ->
                endUnpaid(
                    subscription.getId(),
                    since,
                    false,
                    since.plus(BillingPeriods.PAST_DUE_TERMINATE_AFTER)));
      } else if (subscription.getStatus() == SubscriptionStatus.PAST_DUE_GRACE
          && !now.isBefore(since.plus(BillingPeriods.PAST_DUE_RESTRICT_AFTER))) {
        jobRunService.runOnce(
            "billing-delinquency-restrict",
            subscription.getOfficeId(),
            "delinquency-restrict:" + subscription.getId() + ":" + since.getEpochSecond(),
            since,
            () -> restrict(subscription.getId(), since));
      }
    }
  }

  public void runPrePaymentExpiry(Instant now) {
    runPrePaymentExpiry(now, invoiceIssuer.stoppedByUnapprovedOffice(now).all());
  }

  private void runPrePaymentExpiry(Instant now, Set<Long> stopped) {
    if (liveChargingGuard.isBlockedForScheduledRun("billing-pre-payment-end")) {
      return;
    }
    Set<Long> testOffices = internalTestOffices.ids();
    for (Subscription subscription :
        subscriptionRepository.findByStatusAndPrePaymentSinceLessThanEqual(
            SubscriptionStatus.PRE_PAYMENT, now.minus(BillingPeriods.PRE_PAYMENT_LIMIT))) {
      if (!liveChargingGuard.officeAllowedForScheduledFirstCharge(subscription.getOfficeId())
          || testOffices.contains(subscription.getOfficeId())
          || stopped.contains(subscription.getId())
          || invoiceIssuer.awaitsLaunchPaidPromotionFirstPayment(subscription.getOfficeId())
          || invoiceIssuer.launchPaidPromotionApplicable(subscription.getOfficeId(), now)) {
        // 출시 유료 프로모션을 신청한 사무소는 계약의 첫 결제 기한까지, 아직 신청하지 않았지만 자격이 있는 사무소는
        // 신청 기간이 끝날 때까지 첫 결제 대기를 끝내지 않는다. 결제 개방이 늦어져 혜택을 잃지 않게 한다.
        continue;
      }
      Instant since = subscription.getPrePaymentSince();
      // 프로모션 때문에 30일을 넘겨 유지한 사무소를 30일 시점으로 소급 종료하면 반환 기간이 이미 지나 버린다.
      // 그래서 종료 시각은 30일 시점과 지금 중 늦은 쪽이다. 멱등키는 그대로 대기 시작 시각을 쓴다.
      Instant limitReached = since.plus(BillingPeriods.PRE_PAYMENT_LIMIT);
      Instant endedAt = limitReached.isAfter(now) ? limitReached : now;
      jobRunService.runOnce(
          "billing-pre-payment-end",
          subscription.getOfficeId(),
          "pre-payment-end:" + subscription.getId() + ":" + since.getEpochSecond(),
          since,
          () -> endUnpaid(subscription.getId(), since, true, endedAt));
    }
  }

  /** 운영자가 다시 실행할 수 있는 청구 작업 이름이다. 첫 청구, 갱신, 청구 재시도다. */
  public static final List<String> RERUNNABLE_CHARGE_JOBS =
      List.of("billing-first-charge", "billing-renewal", "billing-retry");

  /**
   * 실패한 청구 작업의 원래 멱등키에서 대상을 복원해 다시 실행할 작업을 만든다. 작업은 구독·청구서의 현재 상태를 다시 검사하므로 이미 성공한 결제를 다시 청구하지 않는다.
   * 키를 해석할 수 없으면 비어 있다.
   */
  public Optional<Runnable> rerunWork(String jobName, String idempotencyKey, Instant now) {
    if (!liveChargingGuard.canRunScheduledCharges()) {
      return Optional.empty();
    }
    String[] parts = idempotencyKey.split(":");
    if (parts.length != 3) {
      return Optional.empty();
    }
    long targetId;
    long scheduledAt;
    try {
      targetId = Long.parseLong(parts[1]);
      scheduledAt = Long.parseLong(parts[2]);
    } catch (NumberFormatException e) {
      return Optional.empty();
    }
    return switch (jobName) {
      case "billing-first-charge" ->
          parts[0].equals("first-charge")
                  && rerunAllowed(
                      targetId, true, Subscription::getFirstBillingScheduledAt, scheduledAt, now)
              ? Optional.of(() -> firstCharge(targetId, now))
              : Optional.empty();
      case "billing-renewal" ->
          parts[0].equals("renewal")
                  && rerunAllowed(
                      targetId, false, Subscription::getCurrentPeriodEnd, scheduledAt, now)
              ? Optional.of(() -> renew(targetId, now))
              : Optional.empty();
      case "billing-retry" ->
          parts[0].equals("retry")
              ? invoiceRepository
                  .findById(targetId)
                  .filter(
                      invoice ->
                          isStillDue(invoice.getNextRetryAt(), scheduledAt, now)
                              && liveChargingGuard.officeAllowedForScheduledRun(
                                  invoice.getOfficeId())
                              && !internalTestOffices.isInternalTest(invoice.getOfficeId())
                              && !invoiceIssuer.stoppedByUnapprovedOffice(
                                  invoice.getSubscriptionId())
                              && !chargeService.awaitsOrderDecision(invoice))
                  .map(
                      invoice ->
                          () ->
                              retry(
                                  invoice.getId(),
                                  invoice.getSubscriptionId(),
                                  invoice.getNextRetryAt()))
              : Optional.empty();
      default -> Optional.empty();
    };
  }

  private static boolean isStillDue(Instant current, long scheduledAt, Instant now) {
    return current != null && current.getEpochSecond() == scheduledAt && !current.isAfter(now);
  }

  private boolean rerunAllowed(
      long subscriptionId,
      boolean firstCharge,
      Function<Subscription, Instant> currentSchedule,
      long scheduledAt,
      Instant now) {
    return subscriptionRepository
        .findById(subscriptionId)
        .filter(subscription -> isStillDue(currentSchedule.apply(subscription), scheduledAt, now))
        .filter(subscription -> !invoiceIssuer.stoppedByUnapprovedOffice(subscription.getId()))
        .map(Subscription::getOfficeId)
        .filter(
            officeId ->
                firstCharge
                    ? liveChargingGuard.officeAllowedForScheduledFirstCharge(officeId)
                    : liveChargingGuard.officeAllowedForScheduledRun(officeId))
        .filter(officeId -> !internalTestOffices.isInternalTest(officeId))
        .isPresent();
  }

  /** KST 전일 승인·취소 거래의 PG 대사다. 영업일마다 한 번만 만든다. */
  public void runDailyReconciliation(Instant now) {
    reconciliationService.runForPreviousDay(now);
  }

  public void runReconciliation() {
    chargeService.reconcileHeldOrders();
  }

  /** 확인 중인 환불을 PG 결제 조회로 완료·실패 확정한다. 취소를 다시 보내지 않는다. 실패해도 다음 주기에 다시 시도한다. */
  public void runRefundVerification() {
    try {
      int resolved = refundProcessing.confirmAllVerifying();
      if (resolved > 0) {
        log.info("확인 중 환불을 확정했습니다. count={}", resolved);
      }
    } catch (RuntimeException e) {
      log.warn("확인 중 환불 확정에 실패했습니다. reason={}", e.getClass().getSimpleName());
    }
  }

  /** 종료한 사무소에 늦게 승인된 결제 가운데 환불 접수가 없는 것을 찾아 접수한다. 실패해도 다음 주기에 다시 시도한다. */
  public void runLateApprovalRefundSweep() {
    try {
      int created = lateApprovalRefunds.sweep();
      if (created > 0) {
        log.warn("종료한 사무소의 늦은 승인 결제 환불을 접수했습니다. count={}", created);
      }
    } catch (RuntimeException e) {
      log.warn("종료한 사무소의 늦은 승인 결제 환불 접수 점검에 실패했습니다.", e);
    }
  }

  private ChargeRun firstCharge(Long subscriptionId, Instant now) {
    ChargeStart start =
        transactionTemplate.execute(
            status -> {
              Subscription subscription = lockedSubscription(subscriptionId);
              liveChargingGuard.requireScheduledFirstChargeOfficeAllowed(
                  subscription.getOfficeId());
              internalTestOffices.requireAutomaticBillingAllowed(subscription.getOfficeId());
              if (promotions.preventsAutomaticCharge(subscriptionId)) {
                return ChargeStart.NOT_CHARGED;
              }
              if (subscription.getStatus() != SubscriptionStatus.TRIAL) {
                return ChargeStart.NOT_CHARGED;
              }
              Instant scheduled = subscription.getFirstBillingScheduledAt();
              Optional<SubscriptionCancellation> cancellation =
                  effectiveCancellation(subscription, now);
              if (cancellation.isPresent()) {
                consentWithdrawals.record(subscription, now);
                subscription.end(cancellation.get().getEffectiveAt());
                subscriptionRepository.save(subscription);
                return ChargeStart.NOT_CHARGED;
              }
              invoiceIssuer.requireOfficeApprovedForCharge(subscriptionId);
              if (!invoiceIssuer.subscriptionChargeRouteExists(subscription)) {
                startPrePayment(subscription, now);
                return ChargeStart.NOT_CHARGED;
              }
              boolean newPaymentMethod =
                  chargeService.requiresNewPaymentMethod(subscription.getOfficeId());
              Optional<BillingInvoice> issued =
                  invoiceRepository.findBySubscriptionIdAndBillingPeriodStart(
                      subscriptionId, scheduled);
              if (issued.isPresent()
                  && !(issued.get().getStatus() == InvoiceStatus.UNBILLED
                      && (newPaymentMethod
                          || invoiceIssuer.chargeRefused(subscription, issued.get())))) {
                return ChargeStart.of(resumableInvoiceId(issued.get()));
              }
              Optional<BillingInvoice> invoice =
                  issued.isEmpty() && hasBillingKey(subscription) && !newPaymentMethod
                      ? invoiceIssuer.issue(
                          subscription, scheduled, BillingPeriods.boundary(scheduled, 1), scheduled)
                      : Optional.empty();
              if (invoice.isEmpty()) {
                logInvoiceNotIssued("첫 청구", subscription);
                startPrePayment(subscription, now);
                return newPaymentMethod
                    ? ChargeStart.PAYMENT_METHOD_REQUIRED
                    : ChargeStart.NOT_CHARGED;
              }
              return ChargeStart.of(invoice.get().getId());
            });
    if (start.invoiceId() == null) {
      return start.outcome();
    }
    try {
      var outcome = chargeService.chargeScheduledFirst(start.invoiceId());
      if (outcome.isVerifying()) {
        transactionTemplate.executeWithoutResult(
            status -> {
              Subscription subscription = lockedSubscription(subscriptionId);
              if (subscription.getStatus() == SubscriptionStatus.TRIAL) {
                subscription.end(now);
                subscriptionRepository.save(subscription);
              }
            });
      }
      return ChargeRun.CHARGE_SENT;
    } catch (BusinessException e) {
      if (stopsChargeJob(e)) {
        throw e;
      }
      log.warn("첫 청구를 건너뜁니다. subscriptionId={} reason={}", subscriptionId, e.getErrorCode());
      if (!chargeRefusedByConsentOrCard(e)) {
        return ChargeRun.NOT_CHARGED;
      }
      return transactionTemplate.execute(
          status -> {
            Subscription subscription = lockedSubscription(subscriptionId);
            invoiceIssuer.requireOfficeApprovedForCharge(subscriptionId);
            BillingInvoice invoice = invoiceRepository.findById(start.invoiceId()).orElseThrow();
            boolean newPaymentMethod =
                chargeService.requiresNewPaymentMethod(subscription.getOfficeId());
            if (subscription.getStatus() != SubscriptionStatus.TRIAL) {
              return ChargeRun.NOT_CHARGED;
            }
            if (!newPaymentMethod
                && hasBillingKey(subscription)
                && !invoiceIssuer.chargeRefused(subscription, invoice)) {
              return leaveDue(invoice, e);
            }
            logInvoiceNotIssued("첫 청구", subscription);
            startPrePayment(subscription, now);
            return newPaymentMethod ? ChargeRun.PAYMENT_METHOD_REQUIRED : ChargeRun.NOT_CHARGED;
          });
    }
  }

  private static boolean chargeRefusedByConsentOrCard(BusinessException e) {
    return e.getErrorCode() == ErrorCode.PAYMENT_METHOD_REQUIRED
        || e.getErrorCode() == ErrorCode.CONSENT_TERMS_MISMATCH;
  }

  private static ChargeRun leaveDue(BillingInvoice invoice, BusinessException refusal) {
    if (invoice.getStatus() == InvoiceStatus.UNBILLED) {
      throw refusal;
    }
    return ChargeRun.NOT_CHARGED;
  }

  private void startPrePayment(Subscription subscription, Instant now) {
    invoiceRepository
        .findBySubscriptionIdAndStatusIn(subscription.getId(), List.of(InvoiceStatus.UNBILLED))
        .forEach(BillingInvoice::markCancelled);
    subscription.enterPrePayment(now);
    subscriptionRepository.save(subscription);
    noticeDispatcher.prePaymentStarted(
        subscription.getOfficeId(), now.plus(BillingPeriods.PRE_PAYMENT_LIMIT));
  }

  /**
   * 결과를 모르는 결제 때문에 보내지 않았거나, 금액 오류와 결제 시스템 설정 문제로 막혔으면 고객이 해결할 수 없으므로 작업을 실패로 남겨 다음 주기나 운영자 재실행으로
   * 다시 시도하게 한다. 성공으로 남기면 같은 키로 다시 실행되지 않아 구독이 청구도 미납 전환도 없이 멈춘다.
   */
  private static boolean stopsChargeJob(BusinessException e) {
    return e.getErrorCode() == ErrorCode.PAYMENT_VERIFYING
        || e.getErrorCode() == ErrorCode.BILLING_AMOUNT_UNSUPPORTED
        || e.getErrorCode() == ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE
        || e.getErrorCode() == ErrorCode.FEATURE_NOT_OPEN;
  }

  /**
   * 같은 청구기간의 청구서가 이미 있으면 새로 만들지 않는다. 아직 청구하지 않은 청구서만 이어서 청구하고, 처리 중·확인 중·실패·완료는 각자의 확인·재시도 경로가 맡으므로
   * 청구하지 않는다.
   */
  private Long resumableInvoiceId(BillingInvoice invoice) {
    if (chargeService.awaitsUnsentRecovery(invoice.getId())) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    return invoice.getStatus() == InvoiceStatus.UNBILLED ? invoice.getId() : null;
  }

  private ChargeRun renew(Long subscriptionId, Instant now) {
    ChargeStart start =
        transactionTemplate.execute(
            status -> {
              Subscription subscription = lockedSubscription(subscriptionId);
              liveChargingGuard.requireScheduledOfficeAllowed(subscription.getOfficeId());
              internalTestOffices.requireAutomaticBillingAllowed(subscription.getOfficeId());
              if (subscription.getStatus() != SubscriptionStatus.ACTIVE
                  || subscription.getCurrentPeriodEnd().isAfter(now)) {
                return ChargeStart.NOT_CHARGED;
              }
              Optional<SubscriptionCancellation> cancellation =
                  effectiveCancellation(subscription, now);
              if (cancellation.isPresent()) {
                consentWithdrawals.record(subscription, now);
                subscription.end(cancellation.get().getEffectiveAt());
                subscriptionRepository.save(subscription);
                return ChargeStart.NOT_CHARGED;
              }
              invoiceIssuer.requireOfficeApprovedForCharge(subscriptionId);
              if (invoiceIssuer.renewalStoppedByLateFirstPayment(subscriptionId)) {
                log.warn("첫 결제 승인이 늦게 확인된 구독이라 자동 갱신하지 않습니다. subscriptionId={}", subscriptionId);
                return ChargeStart.NOT_CHARGED;
              }
              Instant periodStart = subscription.getCurrentPeriodEnd();
              Optional<BillingInvoice> issued =
                  invoiceRepository.findBySubscriptionIdAndBillingPeriodStart(
                      subscriptionId, periodStart);
              if (issued.isPresent()) {
                if (issued.get().isUnpaid()
                    && invoiceIssuer.launchRenewalInvoiceProofMissing(issued.get())) {
                  endWithoutRenewalConsent(subscription, periodStart);
                  noticeDispatcher.launchRenewalEnded(subscription.getOfficeId());
                  return ChargeStart.NOT_CHARGED;
                }
                if (issued.get().getStatus() == InvoiceStatus.UNBILLED
                    && (invoiceIssuer.flatRateConsentMissing(subscription)
                        || invoiceIssuer.chargeRefused(subscription, issued.get()))) {
                  pastDueWithoutConsent(subscription, periodStart);
                  return ChargeStart.NOT_CHARGED;
                }
                if (issued.get().getStatus() == InvoiceStatus.UNBILLED
                    && chargeService.requiresNewPaymentMethod(subscription.getOfficeId())) {
                  pastDueForNewPaymentMethod(subscription, issued.get(), now);
                  return ChargeStart.PAYMENT_METHOD_REQUIRED;
                }
                return ChargeStart.of(resumableInvoiceId(issued.get()));
              }
              if (invoiceIssuer.launchRenewalConsentMissing(
                  subscription.getOfficeId(), periodStart)) {
                endWithoutRenewalConsent(subscription, periodStart);
                noticeDispatcher.launchRenewalEnded(subscription.getOfficeId());
                return ChargeStart.NOT_CHARGED;
              }
              if (endsWithoutPriceConsent(subscription, periodStart, now)) {
                return ChargeStart.NOT_CHARGED;
              }
              Instant periodEnd = nextBoundary(subscription.getCycleAnchorAt(), periodStart);
              Optional<BillingInvoice> invoice =
                  hasBillingKey(subscription)
                      ? invoiceIssuer.issue(subscription, periodStart, periodEnd, periodStart)
                      : Optional.empty();
              if (invoice.isEmpty()) {
                logInvoiceNotIssued("갱신", subscription);
                subscription.startPastDue(periodStart);
                subscriptionRepository.save(subscription);
                if (hasBillingKey(subscription)) {
                  noticeDispatcher.renewalNotProcessedNoConsent(subscription.getOfficeId());
                }
                return ChargeStart.NOT_CHARGED;
              }
              if (chargeService.requiresNewPaymentMethod(subscription.getOfficeId())) {
                pastDueForNewPaymentMethod(subscription, invoice.get(), now);
                return ChargeStart.PAYMENT_METHOD_REQUIRED;
              }
              return ChargeStart.of(invoice.get().getId());
            });
    if (start.invoiceId() == null) {
      return start.outcome();
    }
    try {
      chargeService.chargeScheduledRenewal(start.invoiceId());
      return ChargeRun.CHARGE_SENT;
    } catch (BusinessException e) {
      if (stopsChargeJob(e)) {
        throw e;
      }
      log.warn("갱신 청구를 건너뜁니다. subscriptionId={} reason={}", subscriptionId, e.getErrorCode());
      if (!chargeRefusedByConsentOrCard(e)) {
        return ChargeRun.NOT_CHARGED;
      }
      return transactionTemplate.execute(
          status -> {
            Subscription subscription = lockedSubscription(subscriptionId);
            invoiceIssuer.requireOfficeApprovedForCharge(subscriptionId);
            BillingInvoice invoice = invoiceRepository.findById(start.invoiceId()).orElseThrow();
            if (subscription.getStatus() != SubscriptionStatus.ACTIVE
                || subscription.getCurrentPeriodEnd().isAfter(now)) {
              return ChargeRun.NOT_CHARGED;
            }
            if (invoice.isUnpaid() && invoiceIssuer.launchRenewalInvoiceProofMissing(invoice)) {
              endWithoutRenewalConsent(subscription, subscription.getCurrentPeriodEnd());
              noticeDispatcher.launchRenewalEnded(subscription.getOfficeId());
              return ChargeRun.NOT_CHARGED;
            }
            if (invoiceIssuer.flatRateConsentMissing(subscription)
                || invoiceIssuer.chargeRefused(subscription, invoice)) {
              pastDueWithoutConsent(subscription, subscription.getCurrentPeriodEnd());
              return ChargeRun.NOT_CHARGED;
            }
            if (!chargeService.requiresNewPaymentMethod(subscription.getOfficeId())) {
              if (hasBillingKey(subscription)) {
                return leaveDue(invoice, e);
              }
              pastDueWithoutConsent(subscription, subscription.getCurrentPeriodEnd());
              return ChargeRun.NOT_CHARGED;
            }
            pastDueForNewPaymentMethod(subscription, invoice, now);
            return ChargeRun.PAYMENT_METHOD_REQUIRED;
          });
    }
  }

  private void pastDueWithoutConsent(Subscription subscription, Instant periodStart) {
    logInvoiceNotIssued("갱신", subscription);
    subscription.startPastDue(periodStart);
    subscriptionRepository.save(subscription);
    if (hasBillingKey(subscription)) {
      noticeDispatcher.renewalNotProcessedNoConsent(subscription.getOfficeId());
    }
  }

  /**
   * 출처를 확인할 수 없는 카드로는 청구하지 않고 기존 미납 유예로 넘겨 카드 재등록을 안내한다. 청구서는 미청구로 남아 재등록 뒤 지금 결제하기가 그대로 쓴다. 유예는
   * 안내를 보낸 지금부터 세어 청구가 멈춰 있던 기간 때문에 바로 제한되거나 종료되지 않게 한다.
   */
  private void pastDueForNewPaymentMethod(
      Subscription subscription, BillingInvoice invoice, Instant now) {
    logInvoiceNotIssued("갱신", subscription);
    subscription.startPastDue(now);
    subscriptionRepository.save(subscription);
    noticeDispatcher.paymentFailed(
        subscription.getOfficeId(),
        invoice.getAmount(),
        FailureCategories.PAYMENT_METHOD_REREGISTRATION_LABEL);
  }

  private void retry(Long invoiceId, Long subscriptionId, Instant selectedRetryAt) {
    boolean eligible =
        Boolean.TRUE.equals(
            transactionTemplate.execute(
                status -> {
                  Subscription subscription = lockedSubscription(subscriptionId);
                  BillingInvoice invoice = invoiceRepository.findById(invoiceId).orElseThrow();
                  liveChargingGuard.requireScheduledOfficeAllowed(invoice.getOfficeId());
                  internalTestOffices.requireAutomaticBillingAllowed(invoice.getOfficeId());
                  invoiceIssuer.requireOfficeApprovedForCharge(subscriptionId);
                  if (invoice.getStatus() == InvoiceStatus.PROCESSING
                      || invoice.getStatus() == InvoiceStatus.VERIFYING) {
                    throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
                  }
                  if (invoice.getStatus() != InvoiceStatus.FAILED
                      || (subscription.getStatus() != SubscriptionStatus.PAST_DUE_GRACE
                          && subscription.getStatus() != SubscriptionStatus.PAST_DUE_RESTRICTED)) {
                    return false;
                  }
                  if (consentChecker.findValid(subscriptionId, invoice.getAmount()).isEmpty()) {
                    log.warn(
                        "재시도를 건너뜁니다. invoiceId={} reason=no_valid_purchase_consent", invoiceId);
                    return false;
                  }
                  return true;
                }));
    if (eligible) {
      try {
        chargeService.chargeScheduledRetry(invoiceId, selectedRetryAt);
      } catch (BusinessException e) {
        if (stopsChargeJob(e)) {
          throw e;
        }
        log.warn("재시도를 건너뜁니다. invoiceId={} reason={}", invoiceId, e.getErrorCode());
      }
    }
  }

  private void requireDelinquencyOffice(Subscription subscription) {
    // 청구 준비와 같은 순서로 구독 잠금 뒤 개방 이력을 잠근다. 닫혔다면 실패로 남겨 재개방 후 같은 키로 재시도한다.
    Long officeId = subscription.getOfficeId();
    advisoryLock.lockSharedForTransaction(LiveBillingOpenings.LOCK_PREFIX + officeId);
    liveChargingGuard.requireScheduledOfficeAllowed(officeId);
    internalTestOffices.requireAutomaticBillingAllowed(officeId);
    invoiceIssuer.requireOfficeApprovedForCharge(subscription.getId());
  }

  private void restrict(Long subscriptionId, Instant since) {
    transactionTemplate.executeWithoutResult(
        status -> {
          Subscription subscription = lockedSubscription(subscriptionId);
          if (subscription.getStatus() == SubscriptionStatus.PAST_DUE_GRACE
              && since.equals(subscription.getPastDueSince())) {
            requireDelinquencyOffice(subscription);
            subscription.restrictPastDue();
            subscriptionRepository.save(subscription);
            noticeDispatcher.suspensionStarted(
                subscription.getOfficeId(),
                since.plus(BillingPeriods.PAST_DUE_RESTRICT_AFTER),
                since.plus(BillingPeriods.PAST_DUE_TERMINATE_AFTER));
          }
        });
  }

  private void endUnpaid(Long subscriptionId, Instant since, boolean prePayment, Instant endedAt) {
    transactionTemplate.executeWithoutResult(
        status -> {
          Subscription subscription = lockedSubscription(subscriptionId);
          if (prePayment) {
            if (subscription.getStatus() != SubscriptionStatus.PRE_PAYMENT
                || !since.equals(subscription.getPrePaymentSince())) {
              return;
            }
            liveChargingGuard.requireScheduledFirstChargeOfficeAllowed(subscription.getOfficeId());
            internalTestOffices.requireAutomaticBillingAllowed(subscription.getOfficeId());
            invoiceIssuer.requireOfficeApprovedForCharge(subscriptionId);
          } else {
            if ((subscription.getStatus() != SubscriptionStatus.PAST_DUE_GRACE
                    && subscription.getStatus() != SubscriptionStatus.PAST_DUE_RESTRICTED)
                || !since.equals(subscription.getPastDueSince())) {
              return;
            }
            requireDelinquencyOffice(subscription);
          }
          List<BillingInvoice> open =
              invoiceRepository.findBySubscriptionIdAndStatusIn(subscriptionId, UNPAID);
          open.forEach(BillingInvoice::markCancelled);
          invoiceRepository.saveAll(open);
          subscription.end(endedAt);
          subscriptionRepository.save(subscription);
          noticeDispatcher.endedUnpaid(
              subscription.getOfficeId(), endedAt, BillingPeriods.returnPeriodEnd(endedAt));
        });
  }

  private boolean endsWithoutPriceConsent(
      Subscription subscription, Instant periodStart, Instant now) {
    Optional<PriceChangeNotice> notice =
        noticeRepository.findBySubscriptionIdAndAppliesFromPeriodStart(
            subscription.getId(), periodStart);
    if (notice.isEmpty() || !notice.get().isConsentRequired() || notice.get().hasTimelyConsent()) {
      return false;
    }
    if (notice.get().getDecision() == PriceChangeDecision.PENDING) {
      notice.get().endWithoutConsent(now);
      noticeRepository.save(notice.get());
    }
    endWithoutRenewalConsent(subscription, periodStart);
    return true;
  }

  private void endWithoutRenewalConsent(Subscription subscription, Instant periodStart) {
    List<BillingInvoice> open =
        invoiceRepository.findBySubscriptionIdAndStatusIn(subscription.getId(), UNPAID);
    open.forEach(BillingInvoice::markCancelled);
    invoiceRepository.saveAll(open);
    subscription.end(periodStart);
    subscriptionRepository.save(subscription);
  }

  private Optional<SubscriptionCancellation> effectiveCancellation(
      Subscription subscription, Instant now) {
    return cancellationRepository
        .findFirstBySubscriptionIdAndRevokedAtIsNullOrderByIdDesc(subscription.getId())
        .filter(cancellation -> cancellation.isEffective(now));
  }

  /** 청구 없이 상태를 넘길 때 남긴다. 결제수단이 있으면 카드 재등록이 필요하거나 구매 동의가 없는 것이다. 사무소·카드 정보와 결제대행 출처 판정은 남기지 않는다. */
  private void logInvoiceNotIssued(String stage, Subscription subscription) {
    if (hasBillingKey(subscription)
        && chargeService.requiresNewPaymentMethod(subscription.getOfficeId())) {
      log.warn(
          "{} 청구를 보내지 않고 카드 재등록을 안내합니다. subscriptionId={}"
              + " reason=payment_method_reregistration_required",
          stage,
          subscription.getId());
    } else if (hasBillingKey(subscription)) {
      log.warn(
          "{} 청구서를 만들지 못해 청구 없이 넘깁니다. subscriptionId={} reason=no_valid_purchase_consent",
          stage,
          subscription.getId());
    } else {
      log.info(
          "{} 청구서를 만들지 못해 청구 없이 넘깁니다. subscriptionId={} reason=no_billing_key",
          stage,
          subscription.getId());
    }
  }

  private boolean hasBillingKey(Subscription subscription) {
    return customerRepository
        .findByOfficeId(subscription.getOfficeId())
        .map(customer -> customer.hasBillingKey())
        .orElse(false);
  }

  private Subscription lockedSubscription(Long subscriptionId) {
    advisoryLock.lockForTransaction("billing:subscription:" + subscriptionId);
    return subscriptionRepository.findById(subscriptionId).orElseThrow();
  }

  /** 첫 청구·갱신 작업 한 건이 끝난 결과다. */
  enum ChargeRun {
    CHARGE_SENT,
    PAYMENT_METHOD_REQUIRED,
    NOT_CHARGED
  }

  private record ChargeStart(Long invoiceId, ChargeRun outcome) {

    static final ChargeStart NOT_CHARGED = new ChargeStart(null, ChargeRun.NOT_CHARGED);
    static final ChargeStart PAYMENT_METHOD_REQUIRED =
        new ChargeStart(null, ChargeRun.PAYMENT_METHOD_REQUIRED);

    static ChargeStart of(Long invoiceId) {
      return invoiceId == null ? NOT_CHARGED : new ChargeStart(invoiceId, ChargeRun.CHARGE_SENT);
    }
  }

  /** 한 번의 첫 청구·갱신 실행에서 이번에 시작한 작업의 결과별 건수다. 이미 끝난 키라 건너뛴 대상은 세지 않는다. */
  public record ChargeRunSummary(
      int chargeSent, int paymentMethodRequired, int notCharged, int failed) {

    static final ChargeRunSummary NONE = new ChargeRunSummary(0, 0, 0, 0);

    public int total() {
      return chargeSent + paymentMethodRequired + notCharged + failed;
    }
  }

  private static final class ChargeRunTally {

    private final Map<ChargeRun, Integer> completed = new EnumMap<>(ChargeRun.class);
    private int failed;

    Runnable counting(Supplier<ChargeRun> work) {
      return () -> {
        ChargeRun outcome;
        try {
          outcome = work.get();
        } catch (RuntimeException e) {
          failed++;
          throw e;
        }
        completed.merge(outcome, 1, Integer::sum);
      };
    }

    ChargeRunSummary summary() {
      return new ChargeRunSummary(
          completed.getOrDefault(ChargeRun.CHARGE_SENT, 0),
          completed.getOrDefault(ChargeRun.PAYMENT_METHOD_REQUIRED, 0),
          completed.getOrDefault(ChargeRun.NOT_CHARGED, 0),
          failed);
    }
  }

  static Instant nextBoundary(Instant anchor, Instant start) {
    Instant base = anchor == null ? start : anchor;
    long months =
        Math.max(
            0,
            ChronoUnit.MONTHS.between(
                YearMonth.from(TimeRules.toDisplay(base)),
                YearMonth.from(TimeRules.toDisplay(start))));
    Instant boundary = BillingPeriods.boundary(base, months);
    while (!boundary.isAfter(start)) {
      boundary = BillingPeriods.boundary(base, ++months);
    }
    return boundary;
  }
}
