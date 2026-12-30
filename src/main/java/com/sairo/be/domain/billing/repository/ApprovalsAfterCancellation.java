package com.sairo.be.domain.billing.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;

@RequiredArgsConstructor
public class ApprovalsAfterCancellation {

  private static final String CANCELLED_AT =
      """
      SELECT GREATEST(c.requested_at, c.effective_at) AS at
        FROM subscription_cancellation c
       WHERE c.effective_at <= :now
         AND (c.revoked_at IS NULL OR c.revoked_at >= c.effective_at)
      """;

  private final JdbcClient jdbcClient;

  public record Approval(long invoiceId, String refundStatus) {

    public String detail() {
      return refundStatus == null
          ? "해지 뒤에 승인된 결제인데 환불 접수가 없음. 구독이 되살아났을 수 있어 직접 확인해야 함"
          : "해지 뒤에 결제가 승인됨. 구독은 끝난 채로 두고 전액 환불을 접수함. 권한자의 처리가 필요함. 환불 상태 " + refundStatus;
    }
  }

  public boolean cancelledSince(long subscriptionId, Instant attemptedAt, Instant now) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM ("
                + CANCELLED_AT
                + " AND c.subscription_id = :subscription) cancelled WHERE at > :attempted)")
        .param("now", Timestamp.from(now))
        .param("subscription", subscriptionId)
        .param("attempted", Timestamp.from(attemptedAt))
        .query(Boolean.class)
        .single();
  }

  public List<Approval> unsettled(Instant now) {
    return jdbcClient
        .sql(
            """
            SELECT i.id AS invoice_id, r.status AS refund_status
              FROM billing_invoice i
              JOIN office o ON o.id = i.office_id AND o.closed_at IS NULL
              LEFT JOIN refund_request r
                ON r.invoice_id = i.id AND r.reason_code = 'LATE_APPROVAL'
             WHERE i.status IN ('PAID', 'PARTIALLY_REFUNDED')
               AND (r.id IS NULL AND i.paid_at > CAST(:now AS timestamptz) - interval '7 days'
                    OR r.status NOT IN ('COMPLETED', 'REJECTED'))
               AND EXISTS (
                   SELECT 1 FROM billing_charge_attempt a
                    WHERE a.invoice_id = i.id AND a.result = 'SUCCESS'
                      AND EXISTS (
                          SELECT 1 FROM ("""
                + CANCELLED_AT
                + """
                           AND c.subscription_id = i.subscription_id) cancelled
                           WHERE at > a.attempted_at AND at <= i.paid_at))
             ORDER BY i.id
            """)
        .param("now", Timestamp.from(now))
        .query((row, n) -> new Approval(row.getLong("invoice_id"), row.getString("refund_status")))
        .list();
  }
}
