package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 출시 유료 프로모션 첫 할인 결제 성공을 혜택 일정으로 기록한다. 결제 반영과 같은 트랜잭션에서만 부른다. 기록이 DB 검사에 막히면 결제 반영 전체가 되돌아가 시도가 확인
 * 중으로 남고, 결제 결과 확인이 다시 반영한다. 혜택 없이 결제만 반영되는 일은 없다. 되돌아간 경우는 {@link #recordFailureIfPromotion}이 별도
 * 트랜잭션에 실패 기록과 오류 로그를 남겨 거래 대사 경보가 운영자에게 알린다.
 */
@Slf4j
@Profile("!migrate")
@Component
public class LaunchPaidPromotionBenefits {

  static final String FAILURE_LOG_TOKEN = "LAUNCH_PAID_BENEFIT_FAILED";
  private static final int FAILURE_CODE_MAX = 80;

  private final JdbcClient jdbc;
  private final BillingInvoiceRepository invoices;
  private final TransactionTemplate independent;

  public LaunchPaidPromotionBenefits(
      JdbcClient jdbc,
      BillingInvoiceRepository invoices,
      PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.invoices = invoices;
    this.independent = new TransactionTemplate(transactionManager);
    this.independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /**
   * 승인된 결제의 반영이 실패해 되돌아간 뒤 부른다. 그 청구서가 혜택을 아직 기록하지 못한 프로모션 첫 할인 결제이면 실패 기록을 남기고 오류 로그를 쓴다. 청구서는 처리
   * 중으로 남아 오래된 처리 중 복구와 결제 결과 확인이 다시 반영하므로, 원인을 고치면 같은 경로로 재처리된다. 기록 자체가 실패해도 원래 오류를 가리지 않는다.
   */
  public void recordFailureIfPromotion(Long invoiceId, RuntimeException cause) {
    String code = failureCode(cause);
    try {
      Integer recorded = independent.execute(status -> insertFailure(invoiceId, code));
      if (recorded != null && recorded > 0) {
        log.error(
            "{} 승인된 프로모션 첫 할인 결제의 혜택 기록이 실패해 결제를 확인 중으로 둡니다. invoiceId={} reason={}",
            FAILURE_LOG_TOKEN,
            invoiceId,
            code);
      }
    } catch (RuntimeException e) {
      log.error(
          "{} 혜택 기록 실패를 남기지 못했습니다. invoiceId={} reason={} recordReason={}",
          FAILURE_LOG_TOKEN,
          invoiceId,
          code,
          e.getClass().getSimpleName());
    }
  }

  private int insertFailure(Long invoiceId, String code) {
    return jdbc.sql(
            """
            INSERT INTO billing_launch_paid_promotion_benefit_failure
                (invoice_id, office_id, failure_code)
            SELECT i.id, i.office_id, :code
              FROM billing_invoice i
              JOIN billing_flat_rate_contract c
                ON c.office_id = i.office_id AND c.kind = 'LAUNCH_PAID_PROMOTION'
             WHERE i.id = :invoice AND i.invoice_kind = 'SUBSCRIPTION'
               AND i.amount = c.promotion_first_amount_won
               AND NOT billing_launch_paid_promotion_withdrawn(c.id)
               AND NOT billing_flat_rate_contract_ended(c.id)
               AND NOT EXISTS (
                   SELECT FROM billing_launch_paid_promotion_benefit b
                    WHERE b.contract_id = c.id)
               AND NOT EXISTS (
                   SELECT FROM billing_launch_paid_promotion_benefit_failure f
                    WHERE f.invoice_id = i.id AND f.failure_code = :code)
            """)
        .param("invoice", invoiceId)
        .param("code", code)
        .update();
  }

  private static String failureCode(RuntimeException cause) {
    String code = cause.getClass().getSimpleName();
    if (code.isEmpty()) {
      code = "UNKNOWN";
    }
    return code.length() > FAILURE_CODE_MAX ? code.substring(0, FAILURE_CODE_MAX) : code;
  }

  /** 이 청구서가 프로모션 첫 할인 결제이면 혜택을 기록하고 구독 이용 기간을 무료 기간 끝까지 늘린다. */
  void recordOnPaid(
      Subscription subscription, BillingInvoice invoice, Instant now, Instant approvedAt) {
    invoices.saveAndFlush(invoice);
    // 발행된 청구서의 조건은 불변이다. 승인일에 시작하는 실제 이용 기간은 별도로 기록한다.
    Instant start =
        approvedAt == null
            ? invoice.getBillingPeriodStart()
            : approvedAt.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    Instant paidEnd = BillingPeriods.boundary(start, 1);
    Optional<Timestamp> freeEnd =
        jdbc.sql(
                """
                INSERT INTO billing_launch_paid_promotion_benefit
                    (contract_id, office_id, subscription_id, first_invoice_id,
                     normal_monthly_amount_won, first_payment_amount_won, discount_amount_won,
                     free_months, free_benefit_amount_won, paid_period_starts_at,
                     paid_period_ends_at, free_period_ends_at, recorded_at)
                SELECT c.id, c.office_id, i.subscription_id, i.id, c.monthly_amount_won,
                       c.promotion_first_amount_won,
                       c.monthly_amount_won - c.promotion_first_amount_won,
                       c.promotion_free_months,
                       c.monthly_amount_won * c.promotion_free_months,
                       :start, :paidEnd,
                       ((CAST(:start AS timestamptz) AT TIME ZONE 'Asia/Seoul')
                           + make_interval(months => 1 + c.promotion_free_months))
                           AT TIME ZONE 'Asia/Seoul',
                       :now
                  FROM billing_flat_rate_contract c
                  JOIN billing_invoice i ON i.id = :invoice AND i.office_id = c.office_id
                 WHERE c.office_id = :office AND c.kind = 'LAUNCH_PAID_PROMOTION'
                   AND i.amount = c.promotion_first_amount_won
                   AND NOT billing_launch_paid_promotion_withdrawn(c.id)
                   AND NOT billing_flat_rate_contract_ended(c.id)
                   AND NOT EXISTS (
                       SELECT FROM billing_launch_paid_promotion_benefit b
                        WHERE b.contract_id = c.id)
                RETURNING free_period_ends_at
                """)
            .param("invoice", invoice.getId())
            .param("office", invoice.getOfficeId())
            .param("start", Timestamp.from(start))
            .param("paidEnd", Timestamp.from(paidEnd))
            .param("now", Timestamp.from(now))
            .query(Timestamp.class)
            .optional();
    if (freeEnd.isEmpty()) {
      throw new IllegalStateException("launch paid promotion first payment has no benefit record");
    }
    if (approvedAt != null) {
      if (subscription.getStatus()
          != com.sairo.be.domain.billing.entity.SubscriptionStatus.ACTIVE) {
        throw new IllegalStateException("inactive subscription at promotion approval");
      }
      subscription.activate(start, paidEnd, start);
    }
    subscription.extendPaidAccessThrough(freeEnd.get().toInstant());
  }

  boolean awaitsFirstPayment(BillingInvoice invoice) {
    if (!"SUBSCRIPTION".equals(invoice.getInvoiceKind())) {
      return false;
    }
    return jdbc.sql(
            """
            SELECT EXISTS (
                SELECT FROM billing_flat_rate_contract c
                 WHERE c.office_id = :office AND c.kind = 'LAUNCH_PAID_PROMOTION'
                   AND c.promotion_first_amount_won = :amount
                   AND NOT billing_launch_paid_promotion_withdrawn(c.id)
                   AND NOT billing_flat_rate_contract_ended(c.id)
                   AND NOT EXISTS (
                       SELECT FROM billing_launch_paid_promotion_benefit b
                        WHERE b.contract_id = c.id))
            """)
        .param("office", invoice.getOfficeId())
        .param("amount", invoice.getAmount())
        .query(Boolean.class)
        .single();
  }
}
