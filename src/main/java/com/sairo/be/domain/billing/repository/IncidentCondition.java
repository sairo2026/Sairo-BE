package com.sairo.be.domain.billing.repository;

import com.sairo.be.domain.billing.service.ReconciliationAlertService;
import com.sairo.be.global.support.PaymentSendLock;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;

public record IncidentCondition(String sql, Map<String, Object> params) {

  public static final IncidentCondition ALWAYS = new IncidentCondition("TRUE", Map.of());

  public static IncidentCondition notClosedByOperatorSince(Instant since) {
    return new IncidentCondition(
        notClosedByOperator("CAST(:title AS text)", "CAST(:since AS timestamptz)"),
        Map.of(
            "since", Timestamp.from(since), "recovery", ReconciliationAlertService.AUTO_RECOVERED));
  }

  public static IncidentCondition stillProcessing(long invoiceId, long attemptId, boolean sending) {
    return new IncidentCondition(
        """
        EXISTS (
            SELECT 1 FROM billing_invoice i
             WHERE i.id = :invoice AND i.status = 'PROCESSING'
               AND (SELECT a.id FROM billing_charge_attempt a
                     WHERE a.invoice_id = i.id ORDER BY a.attempt_no DESC LIMIT 1) = :attempt
               AND :sending = (
                   hashtextextended(CAST(:lock AS text) || i.id, 0) IN ("""
            + PaymentSendLock.SHARED_LOCKS
            + "))) ",
        Map.of(
            "invoice",
            invoiceId,
            "attempt",
            attemptId,
            "sending",
            sending,
            "lock",
            PaymentSendLock.BILLING_INVOICE));
  }

  static String notClosedByOperator(String title, String since) {
    return """
        NOT EXISTS (
            SELECT 1 FROM incident_log handled
             WHERE handled.title = %s
               AND handled.status IN ('RECOVERED', 'CLOSED')
               AND strpos(COALESCE(handled.summary, ''), :recovery) = 0
               AND handled.detected_at >= %s)
        """
        .formatted(title, since);
  }
}
