package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.InvoiceStatus;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.global.support.AdvisoryLock;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 출시 유료 프로모션 첫 결제 청구서가 PG 확정 환불로 전액 환불되면 구독과 무료 혜택을 끝낸다. 환불 완료 트랜잭션이 커밋된 뒤 같은 규칙을 한 번 적용하고, 놓친 건은
 * 주기 작업이 같은 규칙으로 닫는다. 두 경로가 같은 판정 쿼리와 같은 잠금을 쓰므로 어느 쪽이 먼저여도 결과가 같다. 종료 기록은 DB가 계약당 한 번만 받는다.
 */
@Slf4j
@Profile("!migrate")
@Service
public class RefundSubscriptionEndService {

  public static final String REASON_CODE = "REFUND_FULL_FIRST_PAYMENT";
  static final String JOB_NAME = "billing-refund-subscription-end";

  private static final List<InvoiceStatus> OPEN_INVOICES =
      List.of(InvoiceStatus.UNBILLED, InvoiceStatus.FAILED);

  private static final String CANDIDATES =
      """
      SELECT b.contract_id, b.office_id, b.subscription_id, b.first_invoice_id,
             (SELECT max(r.id) FROM refund_request r
               WHERE r.invoice_id = i.id AND r.status = 'COMPLETED') AS refund_id,
             (SELECT max(r.resolved_at) FROM refund_request r
               WHERE r.invoice_id = i.id AND r.status = 'COMPLETED') AS completed_at,
             CASE WHEN EXISTS (
                      SELECT FROM refund_request r
                       WHERE r.invoice_id = i.id AND r.status = 'COMPLETED'
                         AND r.reason_code IN ('WITHDRAWAL_REQUEST', 'LEGAL_WITHDRAWAL',
                                               'FIRST_PAYMENT_FULL_REFUND'))
                       AND NOT EXISTS (
                      SELECT FROM refund_request r
                       WHERE r.invoice_id = i.id AND r.status = 'COMPLETED'
                         AND r.reason_code NOT IN ('WITHDRAWAL_REQUEST', 'LEGAL_WITHDRAWAL',
                                                   'FIRST_PAYMENT_FULL_REFUND'))
                  THEN 'OWNER_REFUND_REQUEST' ELSE 'INTERNAL_TEST_OFFICE' END AS basis
        FROM billing_launch_paid_promotion_benefit b
        JOIN billing_invoice i ON i.id = b.first_invoice_id AND i.office_id = b.office_id
        JOIN subscription s ON s.id = b.subscription_id
       WHERE i.invoice_kind = 'SUBSCRIPTION' AND i.status = 'FULLY_REFUNDED'
         AND (CAST(:invoice AS bigint) IS NULL OR i.id = CAST(:invoice AS bigint))
         AND EXISTS (SELECT FROM refund_request r WHERE r.invoice_id = i.id AND r.status = 'COMPLETED')
         AND NOT billing_launch_paid_promotion_refund_closed(b.contract_id)
         AND (billing_internal_test_office(b.office_id)
              OR (EXISTS (
                      SELECT FROM refund_request r
                       WHERE r.invoice_id = i.id AND r.status = 'COMPLETED'
                         AND r.reason_code IN ('WITHDRAWAL_REQUEST', 'LEGAL_WITHDRAWAL',
                                               'FIRST_PAYMENT_FULL_REFUND'))
                  AND NOT EXISTS (
                      SELECT FROM refund_request r
                       WHERE r.invoice_id = i.id AND r.status = 'COMPLETED'
                         AND r.reason_code NOT IN ('WITHDRAWAL_REQUEST', 'LEGAL_WITHDRAWAL',
                                                   'FIRST_PAYMENT_FULL_REFUND'))))
         AND NOT billing_launch_paid_promotion_withdrawn(b.contract_id)
         AND NOT EXISTS (
             SELECT FROM billing_invoice o
              WHERE o.office_id = b.office_id AND o.invoice_kind = 'SUBSCRIPTION' AND o.id <> i.id
                AND (o.paid_at IS NOT NULL
                     OR o.status IN ('PAID', 'PARTIALLY_REFUNDED', 'PROCESSING', 'VERIFYING')))
         AND NOT EXISTS (
             SELECT FROM refund_request r
              WHERE r.office_id = b.office_id AND r.status IN ('PROCESSING', 'VERIFYING'))
         AND NOT EXISTS (
             SELECT FROM billing_flat_rate_contract c
              WHERE c.office_id = b.office_id AND c.id <> b.contract_id
                AND NOT billing_launch_paid_promotion_withdrawn(c.id))
         AND NOT EXISTS (
             SELECT FROM subscription_cancellation sc
              WHERE sc.subscription_id = s.id AND sc.revoked_at IS NULL
                AND sc.effective_at <= clock_timestamp())
       ORDER BY b.contract_id
      """;

  public enum Outcome {
    ENDED,
    NOT_ELIGIBLE,
    LOCK_BUSY,
    DISABLED
  }

  private final JdbcClient jdbcClient;
  private final AdvisoryLock advisoryLock;
  private final SubscriptionRepository subscriptionRepository;
  private final BillingInvoiceRepository invoiceRepository;
  private final ConsentWithdrawals consentWithdrawals;
  private final PromotionService promotions;
  private final BillingNoticeDispatcher noticeDispatcher;
  private final SystemJobRunService jobRunService;
  private final TransactionTemplate transaction;
  private final Clock clock;
  private final boolean enabled;

  public RefundSubscriptionEndService(
      JdbcClient jdbcClient,
      AdvisoryLock advisoryLock,
      SubscriptionRepository subscriptionRepository,
      BillingInvoiceRepository invoiceRepository,
      ConsentWithdrawals consentWithdrawals,
      PromotionService promotions,
      BillingNoticeDispatcher noticeDispatcher,
      SystemJobRunService jobRunService,
      PlatformTransactionManager transactionManager,
      Clock clock,
      @Value("${sairo.billing.refund-subscription-end-enabled:false}") boolean enabled) {
    this.jdbcClient = jdbcClient;
    this.advisoryLock = advisoryLock;
    this.subscriptionRepository = subscriptionRepository;
    this.invoiceRepository = invoiceRepository;
    this.consentWithdrawals = consentWithdrawals;
    this.promotions = promotions;
    this.noticeDispatcher = noticeDispatcher;
    this.jobRunService = jobRunService;
    this.transaction = new TransactionTemplate(transactionManager);
    this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.clock = clock;
    this.enabled = enabled;
  }

  public boolean enabled() {
    return enabled;
  }

  /** 환불 완료가 커밋된 뒤 규칙을 한 번 적용한다. 실패해도 환불 완료는 그대로이고 주기 작업이 이어서 닫는다. */
  public void afterRefundCompleted(long invoiceId) {
    if (!enabled) {
      return;
    }
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              endQuietly(invoiceId);
            }
          });
      return;
    }
    endQuietly(invoiceId);
  }

  private void endQuietly(long invoiceId) {
    try {
      endForInvoice(invoiceId, true);
    } catch (RuntimeException e) {
      log.warn("전액 환불 구독 종료를 적용하지 못했습니다. 주기 작업이 다시 시도합니다. invoiceId={}", invoiceId, e);
    }
  }

  /** 주기 작업이다. 이미 환불이 끝난 건을 같은 규칙으로 닫고 닫은 수를 돌려준다. 꺼져 있으면 아무것도 하지 않고 작업 키도 쓰지 않는다. */
  public int sweep() {
    if (!enabled) {
      return 0;
    }
    int ended = 0;
    for (Candidate candidate : candidates(null)) {
      boolean[] done = {false};
      jobRunService.runOnce(
          JOB_NAME,
          candidate.officeId(),
          "refund-subscription-end:" + candidate.contractId(),
          candidate.completedAt() == null ? clock.instant() : candidate.completedAt(),
          () -> {
            Outcome outcome = endForInvoice(candidate.invoiceId(), false);
            if (outcome != Outcome.ENDED) {
              throw new SystemJobFailure(outcome.name());
            }
            done[0] = true;
          });
      if (done[0]) {
        ended++;
      }
    }
    return ended;
  }

  /** 같은 판정 쿼리를 잠금 아래에서 다시 돌려 조건이 그대로일 때만 끝낸다. */
  public Outcome endForInvoice(long invoiceId, boolean tryLock) {
    if (!enabled) {
      return Outcome.DISABLED;
    }
    List<Candidate> observed = candidates(invoiceId);
    if (observed.isEmpty()) {
      return Outcome.NOT_ELIGIBLE;
    }
    long subscriptionId = observed.getFirst().subscriptionId();
    Outcome outcome =
        transaction.execute(
            status -> {
              String subscriptionKey = "billing:subscription:" + subscriptionId;
              if (tryLock) {
                if (!advisoryLock.tryLockForTransaction(subscriptionKey)) {
                  return Outcome.LOCK_BUSY;
                }
              } else {
                advisoryLock.lockForTransaction(subscriptionKey);
              }
              advisoryLock.lockForTransaction("billing:invoice:" + invoiceId);
              List<Candidate> locked = candidates(invoiceId);
              if (locked.isEmpty()) {
                return Outcome.NOT_ELIGIBLE;
              }
              close(locked.getFirst());
              return Outcome.ENDED;
            });
    return outcome == null ? Outcome.NOT_ELIGIBLE : outcome;
  }

  private void close(Candidate candidate) {
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    Subscription subscription =
        subscriptionRepository.findById(candidate.subscriptionId()).orElseThrow();
    boolean ended = subscription.getStatus() != SubscriptionStatus.ENDED;
    if (ended) {
      List<BillingInvoice> open =
          invoiceRepository.findBySubscriptionIdAndStatusIn(subscription.getId(), OPEN_INVOICES);
      open.forEach(BillingInvoice::markCancelled);
      invoiceRepository.saveAll(open);
      consentWithdrawals.record(subscription, now);
      subscription.end(now);
      subscriptionRepository.saveAndFlush(subscription);
      promotions.onSubscriptionEnded(subscription.getId(), "ENDED", now);
    }
    jdbcClient
        .sql(
            """
            INSERT INTO billing_launch_paid_promotion_refund_closure
                (contract_id, office_id, subscription_id, first_invoice_id, refund_request_id,
                 reason_code, basis)
            VALUES (:contract, :office, :subscription, :invoice, :refund, :reason, :basis)
            """)
        .param("contract", candidate.contractId())
        .param("office", candidate.officeId())
        .param("subscription", candidate.subscriptionId())
        .param("invoice", candidate.invoiceId())
        .param("refund", candidate.refundId())
        .param("reason", REASON_CODE)
        .param("basis", candidate.basis())
        .update();
    if (ended) {
      noticeDispatcher.subscriptionEndedByFullRefund(candidate.officeId());
    }
  }

  private List<Candidate> candidates(Long invoiceId) {
    return jdbcClient
        .sql(CANDIDATES)
        .param("invoice", invoiceId)
        .query(
            (rs, row) ->
                new Candidate(
                    rs.getObject("contract_id", UUID.class),
                    rs.getLong("office_id"),
                    rs.getLong("subscription_id"),
                    rs.getLong("first_invoice_id"),
                    rs.getLong("refund_id"),
                    rs.getTimestamp("completed_at") == null
                        ? null
                        : rs.getTimestamp("completed_at").toInstant(),
                    rs.getString("basis")))
        .list();
  }

  record Candidate(
      UUID contractId,
      long officeId,
      long subscriptionId,
      long invoiceId,
      long refundId,
      Instant completedAt,
      String basis) {}
}
