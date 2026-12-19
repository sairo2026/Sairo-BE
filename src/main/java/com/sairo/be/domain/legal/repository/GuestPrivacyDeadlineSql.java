package com.sairo.be.domain.legal.repository;

import com.sairo.be.domain.legal.service.GuestPrivacyDeadline;

public final class GuestPrivacyDeadlineSql {
  private GuestPrivacyDeadlineSql() {}

  private static String formalConversionAt(String receivedAt, String verifiedRequestId) {
    return """
    (SELECT min(e.occurred_at) FROM privacy_request_event e
      WHERE e.privacy_request_id = %s AND e.event_type = 'RECEIVED'
        AND e.previous_status IS NULL AND e.new_status = 'RECEIVED'
        AND e.actor_operator_id IS NOT NULL AND e.occurred_at >= %s)
    """
        .formatted(verifiedRequestId, receivedAt)
        .strip();
  }

  private static String resultDueAt(String receivedAt, String verifiedRequestId) {
    return "LEAST("
        + receivedAt
        + " + interval '"
        + 24 * GuestPrivacyDeadline.DAYS_FROM_INTAKE
        + " hours', "
        + formalConversionAt(receivedAt, verifiedRequestId)
        + " + interval '"
        + 24 * GuestPrivacyDeadline.DAYS_FROM_CONVERSION
        + " hours')";
  }

  public static final String PUBLIC_DUE_AT =
      resultDueAt("i.received_at", "CASE WHEN i.verification_status = 'VERIFIED' THEN p.id END");

  public static final String FOLLOWUP_CONVERTED_AT = formalConversionAt("i.received_at", "r.id");

  public static final String OPERATOR_DUE_AT =
      "COALESCE("
          + resultDueAt("g.received_at", "CASE WHEN g.id IS NOT NULL THEN r.id END")
          + ", r.legal_due_at)";
}
