package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.BillingChargeAttempt;
import com.sairo.be.domain.billing.repository.BillingChargeAttemptRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.BillingChargeService.MissingOrders;
import com.sairo.be.domain.billing.service.BillingReconciliationService.Entry;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PaymentGateway.PaymentResult;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.support.AdvisoryLock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@RequiredArgsConstructor
@Component
public class ClosedOrderRecheck {

  static final Duration RECHECK_AFTER = Duration.ofDays(1);

  private final SubscriptionRepository subscriptionRepository;
  private final BillingChargeAttemptRepository attemptRepository;
  private final BillingQueryRepository queryRepository;
  private final PaymentGatewayRouter paymentGatewayRouter;
  private final BillingReconciliationService reconciliation;
  private final ReconciliationAlertService alerts;
  private final AdvisoryLock advisoryLock;
  private final TransactionTemplate transactionTemplate;
  private final Clock clock;

  MissingOrders recheck(Long officeId) {
    Long subscriptionId = subscriptionRepository.findIdByOfficeId(officeId).orElse(null);
    if (subscriptionId == null) {
      return MissingOrders.NONE;
    }
    List<BillingChargeAttempt> closed =
        attemptRepository.findClosedOnUnpaidInvoices(
            subscriptionId, clock.instant().minus(RECHECK_AFTER));
    Map<Long, Instant> missing = new HashMap<>();
    for (BillingChargeAttempt attempt : closed) {
      if (BillingChargeService.declined(attempt)) {
        continue;
      }
      PaymentResult found = inquire(attempt);
      if (found.status() == PaymentStatus.VERIFYING) {
        continue;
      }
      if (found.status() == PaymentStatus.FAILED && released(attempt, found.failureCode())) {
        missing.put(attempt.getId(), attempt.getResolvedAt());
      } else if (found.status() == PaymentStatus.SUCCEEDED
          || wasCanceled(attempt, found.failureCode())) {
        report(subscriptionId, attempt);
      }
    }
    return new MissingOrders(missing);
  }

  private boolean released(BillingChargeAttempt attempt, String failureCode) {
    return wasCanceled(attempt, failureCode)
        ? queryRepository.gatewayPaymentResolved(attempt.getPgOrderId())
        : PaymentGateway.ORDER_NOT_FOUND.equals(failureCode)
            || FailureCategories.isConfirmedDecline(failureCode);
  }

  private static boolean wasCanceled(BillingChargeAttempt attempt, String failureCode) {
    return BillingChargeService.canceled(attempt)
        || FailureCategories.ORDER_CANCELED.equals(failureCode);
  }

  private PaymentResult inquire(BillingChargeAttempt attempt) {
    try {
      return paymentGatewayRouter.inquire(attempt.getPgOrderId(), attempt.provenance());
    } catch (RuntimeException e) {
      log.warn(
          "닫힌 결제의 주문 조회에 실패했습니다. invoiceId={} reason={}",
          attempt.getInvoiceId(),
          e.getClass().getSimpleName());
      return new PaymentResult(PaymentStatus.VERIFYING, null, null);
    }
  }

  private void report(Long subscriptionId, BillingChargeAttempt attempt) {
    String orderId = attempt.getPgOrderId();
    log.error("실패로 닫힌 결제의 승인 기록을 결제대행사에서 찾았습니다. invoiceId={}", attempt.getInvoiceId());
    try {
      Entry entry = reconciliation.approvedElsewhere(orderId);
      Instant now = clock.instant();
      boolean recorded =
          Boolean.TRUE.equals(
              transactionTemplate.execute(
                  status -> {
                    advisoryLock.lockForTransaction("billing:subscription:" + subscriptionId);
                    if (!reconciliation.recordOnce(now, entry)) {
                      return false;
                    }
                    alerts.open(orderId, now);
                    return true;
                  }));
      if (recorded) {
        alerts.send(orderId, now);
      }
    } catch (RuntimeException e) {
      log.error(
          "승인 기록을 찾은 결제의 경보를 남기지 못했습니다. invoiceId={} reason={}",
          attempt.getInvoiceId(),
          e.getClass().getSimpleName());
    }
  }
}
