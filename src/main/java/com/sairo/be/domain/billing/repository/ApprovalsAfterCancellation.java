package com.sairo.be.domain.billing.repository;

import com.sairo.be.domain.billing.service.ReconciliationAlertService;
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

  public record Approval(long invoiceId, String refundStatus, Instant paidAt) {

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
            SELECT i.id AS invoice_id, r.status AS refund_status, i.paid_at
              FROM billing_invoice i
              LEFT JOIN refund_request r
                ON r.invoice_id = i.id AND r.reason_code = 'LATE_APPROVAL'
             WHERE i.status IN ('PAID', 'PARTIALLY_REFUNDED')
               AND (r.status NOT IN ('COMPLETED', 'REJECTED')
                    OR r.id IS NULL AND\s"""
                + IncidentCondition.notClosedByOperator("CAST(:title AS text) || i.id", "i.paid_at")
                + """
                   )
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
        .param("title", ReconciliationAlertService.APPROVED_AFTER_CANCELLATION_TITLE)
        .param("recovery", ReconciliationAlertService.AUTO_RECOVERED)
        .query(
            (row, n) ->
                new Approval(
                    row.getLong("invoice_id"),
                    row.getString("refund_status"),
                    row.getTimestamp("paid_at").toInstant()))
        .list();
  }
}
