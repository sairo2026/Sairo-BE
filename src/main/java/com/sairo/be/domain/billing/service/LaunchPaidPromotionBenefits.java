package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 출시 유료 프로모션 첫 할인 결제 성공을 혜택 일정으로 기록한다. 결제 반영과 같은 트랜잭션에서만 부른다. 기록이 DB 검사에 막히면 결제 반영 전체가 되돌아가 시도가 확인
 * 중으로 남고, 결제 결과 확인이 다시 반영한다. 혜택 없이 결제만 반영되는 일은 없다.
 */
@Profile("!migrate")
@Component
public class LaunchPaidPromotionBenefits {

  private final JdbcClient jdbc;
  private final BillingInvoiceRepository invoices;

  public LaunchPaidPromotionBenefits(JdbcClient jdbc, BillingInvoiceRepository invoices) {
    this.jdbc = jdbc;
    this.invoices = invoices;
  }

  /** 이 청구서가 프로모션 첫 할인 결제이면 혜택을 기록하고 구독 이용 기간을 무료 기간 끝까지 늘린다. */
  public void recordOnPaid(Subscription subscription, BillingInvoice invoice, Instant now) {
    if (!"SUBSCRIPTION".equals(invoice.getInvoiceKind()) || !awaitsFirstPayment(invoice)) {
      return;
    }
    invoices.saveAndFlush(invoice);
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
                       i.billing_period_start, i.billing_period_end,
                       ((i.billing_period_start AT TIME ZONE 'Asia/Seoul')
                           + make_interval(months => 1 + c.promotion_free_months))
                           AT TIME ZONE 'Asia/Seoul',
                       :now
                  FROM billing_flat_rate_contract c
                  JOIN billing_invoice i ON i.id = :invoice AND i.office_id = c.office_id
                 WHERE c.office_id = :office AND c.kind = 'LAUNCH_PAID_PROMOTION'
                   AND i.amount = c.promotion_first_amount_won
                   AND NOT EXISTS (
                       SELECT FROM billing_launch_paid_promotion_benefit b
                        WHERE b.contract_id = c.id)
                RETURNING free_period_ends_at
                """)
            .param("invoice", invoice.getId())
            .param("office", invoice.getOfficeId())
            .param("now", Timestamp.from(now))
            .query(Timestamp.class)
            .optional();
    if (freeEnd.isEmpty()) {
      throw new IllegalStateException("launch paid promotion first payment has no benefit record");
    }
    subscription.extendPaidAccessThrough(freeEnd.get().toInstant());
  }

  private boolean awaitsFirstPayment(BillingInvoice invoice) {
    return jdbc.sql(
            """
            SELECT EXISTS (
                SELECT FROM billing_flat_rate_contract c
                 WHERE c.office_id = :office AND c.kind = 'LAUNCH_PAID_PROMOTION'
                   AND c.promotion_first_amount_won = :amount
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
