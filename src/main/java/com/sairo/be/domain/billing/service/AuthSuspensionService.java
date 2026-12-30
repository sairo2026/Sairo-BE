package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.InvoiceStatus;
import com.sairo.be.domain.billing.entity.RefundReasonCode;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.RevokedOfficeSettlements.RevokedOffice;
import com.sairo.be.domain.billing.repository.RevokedOfficeSettlements.State;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class AuthSuspensionService {

  public static final Duration REAUTH_WINDOW = Duration.ofDays(30);

  private static final List<InvoiceStatus> UNPAID =
      List.of(InvoiceStatus.UNBILLED, InvoiceStatus.FAILED);

  private final SubscriptionRepository subscriptionRepository;
  private final BillingInvoiceRepository invoiceRepository;
  private final RemainingPeriodRefunds remainingPeriodRefunds;
  private final BillingQueryRepository queryRepository;
  private final ConsentWithdrawals consentWithdrawals;
  private final BillingNoticeDispatcher noticeDispatcher;
  private final AdvisoryLock advisoryLock;
  private final PromotionService promotions;
  private final TransactionTemplate transactionTemplate;
  private final Clock clock;
  private final boolean settlementEnabled;

  public AuthSuspensionService(
      SubscriptionRepository subscriptionRepository,
      BillingInvoiceRepository invoiceRepository,
      RemainingPeriodRefunds remainingPeriodRefunds,
      BillingQueryRepository queryRepository,
      ConsentWithdrawals consentWithdrawals,
      BillingNoticeDispatcher noticeDispatcher,
      AdvisoryLock advisoryLock,
      PromotionService promotions,
      TransactionTemplate transactionTemplate,
      Clock clock,
      @Value("${sairo.billing.revoked-office-settlement-enabled:false}")
          boolean settlementEnabled) {
    this.subscriptionRepository = subscriptionRepository;
    this.invoiceRepository = invoiceRepository;
    this.remainingPeriodRefunds = remainingPeriodRefunds;
    this.queryRepository = queryRepository;
    this.consentWithdrawals = consentWithdrawals;
    this.noticeDispatcher = noticeDispatcher;
    this.advisoryLock = advisoryLock;
    this.promotions = promotions;
    this.transactionTemplate = transactionTemplate;
    this.clock = clock;
    this.settlementEnabled = settlementEnabled;
  }

  public boolean settlementEnabled() {
    return settlementEnabled;
  }

  public void settleRevokedOffices() {
    if (!settlementEnabled) {
      return;
    }
    queryRepository.revokedOffices().stream()
        .filter(RevokedOffice::settles)
        .forEach(revoked -> settleRevokedOffice(revoked.officeId()));
  }

  public void settleRevokedOffice(long officeId) {
    if (!settlementEnabled) {
      return;
    }
    try {
      transactionTemplate.executeWithoutResult(status -> settle(officeId));
    } catch (RuntimeException e) {
      log.error("인증이 취소된 사무소의 구독을 정리하지 못했습니다. 다음 주기에 다시 처리합니다. officeId={}", officeId, e);
    }
  }

  private void settle(long officeId) {
    Optional<Long> subscriptionId = lockSubscription(officeId);
    if (subscriptionId.isEmpty()) {
      return;
    }
    Optional<RevokedOffice> found =
        queryRepository.revokedOffice(officeId).filter(RevokedOffice::settles);
    if (found.isEmpty()) {
      return;
    }
    RevokedOffice revoked = found.get();
    Subscription subscription = subscriptionRepository.findById(subscriptionId.get()).orElseThrow();
    if (revoked.state() == State.PROMOTION_REFUND_DUE) {
      remainingPeriodRefunds.request(
          subscription, revoked.revokedAt(), RefundReasonCode.AUTH_SUSPENSION);
      return;
    }
    suspend(subscription, revoked.revokedAt(), clock.instant());
  }

  public Optional<Long> lockSubscription(long officeId) {
    Optional<Long> subscriptionId = subscriptionRepository.findIdByOfficeId(officeId);
    subscriptionId.ifPresent(id -> advisoryLock.lockForTransaction("billing:subscription:" + id));
    return subscriptionId;
  }

  public Optional<Instant> resumeDeadline(long officeId) {
    if (!settlementEnabled) {
      return Optional.empty();
    }
    return queryRepository
        .revokedOffice(officeId)
        .filter(RevokedOffice::automaticallySuspended)
        .map(revoked -> revoked.revokedAt().plus(REAUTH_WINDOW));
  }

  @Transactional
  public void suspend(Long officeId, Instant now) {
    lockSubscription(officeId)
        .flatMap(subscriptionRepository::findById)
        .ifPresent(subscription -> suspend(subscription, now, now));
  }

  private void suspend(Subscription subscription, Instant suspendedAt, Instant now) {
    SubscriptionStatus status = subscription.getStatus();
    if (status == SubscriptionStatus.SUSPENDED || status == SubscriptionStatus.ENDED) {
      return;
    }
    Long remainingTrialSeconds = remainingTrialSeconds(subscription, suspendedAt);
    List<BillingInvoice> unpaid =
        invoiceRepository.findBySubscriptionIdAndStatusIn(subscription.getId(), UNPAID);
    unpaid.forEach(BillingInvoice::markCancelled);
    invoiceRepository.saveAll(unpaid);
    remainingPeriodRefunds.request(subscription, suspendedAt, RefundReasonCode.AUTH_SUSPENSION);
    consentWithdrawals.record(subscription, now);
    subscription.suspend(suspendedAt, remainingTrialSeconds);
    subscriptionRepository.save(subscription);
    promotions.onAuthSuspended(subscription.getId());
  }

  @Transactional
  public Subscription resume(Long officeId, Instant now) {
    Subscription subscription =
        lockSubscription(officeId)
            .flatMap(subscriptionRepository::findById)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (subscription.getStatus() != SubscriptionStatus.SUSPENDED
        || !now.isBefore(subscription.getSuspendedAt().plus(REAUTH_WINDOW))) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Long remaining = subscription.getTrialRemainingSeconds();
    if (promotions.onAuthResumed(subscription, now)) {
      // The promotion retains its original end date; suspension never grants extra free time.
    } else if (remaining != null && remaining > 0 && subscription.getTrialEventId() != null) {
      subscription.resumeTrial(now.plusSeconds(remaining));
    } else if (fixedTrialRemains(subscription, now)) {
      subscription.resumeTrial(subscription.getTrialEndsAt());
    } else {
      subscription.resumeToPrePayment(now);
    }
    Subscription saved = subscriptionRepository.save(subscription);
    noticeDispatcher.authResumed(
        officeId, queryRepository.findRegistrationIdByOffice(officeId).orElse(null));
    return saved;
  }

  @Transactional
  public int expireSuspensions(Instant now) {
    int ended = 0;
    for (Subscription subscription :
        subscriptionRepository.findByStatusIn(List.of(SubscriptionStatus.SUSPENDED))) {
      Instant deadline = subscription.getSuspendedAt().plus(REAUTH_WINDOW);
      if (!now.isBefore(deadline)) {
        advisoryLock.lockForTransaction("billing:subscription:" + subscription.getId());
        subscription.end(deadline);
        subscriptionRepository.save(subscription);
        promotions.onAuthExpired(subscription.getId(), deadline);
        noticeDispatcher.authSuspensionExpired(
            subscription.getOfficeId(),
            queryRepository.findRegistrationIdByOffice(subscription.getOfficeId()).orElse(null),
            deadline,
            BillingPeriods.returnPeriodEnd(deadline));
        ended++;
      }
    }
    return ended;
  }

  private boolean fixedTrialRemains(Subscription subscription, Instant now) {
    return subscription.getTrialEventId() != null
        && subscription.getTrialEndsAt() != null
        && now.isBefore(subscription.getTrialEndsAt())
        && queryRepository.findTrialEventFixedEnd(subscription.getTrialEventId()).isPresent();
  }

  private Long remainingTrialSeconds(Subscription subscription, Instant now) {
    if (subscription.getStatus() != SubscriptionStatus.TRIAL
        || subscription.getTrialEndsAt() == null
        || subscription.getTrialEventId() == null) {
      return null;
    }
    boolean fixedEnd =
        queryRepository.findTrialEventFixedEnd(subscription.getTrialEventId()).isPresent();
    if (fixedEnd) {
      return null;
    }
    return Math.max(0, Duration.between(now, subscription.getTrialEndsAt()).toSeconds());
  }
}
