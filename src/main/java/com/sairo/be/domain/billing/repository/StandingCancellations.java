package com.sairo.be.domain.billing.repository;

public final class StandingCancellations {

  public static final String STANDING =
      """
      c.revoked_at IS NULL AND NOT EXISTS (
          SELECT 1 FROM billing_charge_attempt a
            JOIN billing_invoice i ON i.id = a.invoice_id
           WHERE i.subscription_id = c.subscription_id AND a.result = 'SUCCESS'
             AND a.attempted_at >= GREATEST(c.requested_at, c.effective_at))
      """;

  private StandingCancellations() {}
}
