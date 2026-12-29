package com.sairo.be.domain.billing.entity;

import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PgEnvironment;
import com.sairo.be.global.port.PgProvenance;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "billing_charge_attempt")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class BillingChargeAttempt {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(name = "invoice_id", nullable = false, updatable = false)
  private Long invoiceId;

  @Column(name = "attempt_no", nullable = false)
  private int attemptNo;

  @Column(name = "attempted_at", nullable = false)
  private Instant attemptedAt;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 12)
  private AttemptResult result;

  @Column(name = "failure_reason", columnDefinition = "text")
  private String failureReason;

  @Enumerated(EnumType.STRING)
  @Column(name = "failure_category", length = 20)
  private FailureCategory failureCategory;

  @Column(name = "pg_transaction_id", length = 200)
  private String pgTransactionId;

  @Column(name = "pg_receipt_url", columnDefinition = "text")
  private String pgReceiptUrl;

  @Column(name = "pg_order_id", nullable = false, length = 64, updatable = false)
  private String pgOrderId;

  @Column(name = "idempotency_key", nullable = false, length = 36)
  private String idempotencyKey;

  @Column(name = "resolved_at")
  private Instant resolvedAt;

  @Enumerated(EnumType.STRING)
  @Column(name = "pg_environment", nullable = false, length = 10, updatable = false)
  private PgEnvironment pgEnvironment = PgEnvironment.UNKNOWN;

  @Column(name = "pg_merchant_id", length = 100, updatable = false)
  private String pgMerchantId;

  @Column(name = "pg_credential_ref", length = 100, updatable = false)
  private String pgCredentialRef;

  public static BillingChargeAttempt begin(
      Long invoiceId,
      int attemptNo,
      String pgOrderId,
      String idempotencyKey,
      Instant now,
      PgProvenance provenance) {
    if (provenance == null || !provenance.isKnown()) {
      throw new IllegalArgumentException("a charge attempt requires a known provenance");
    }
    BillingChargeAttempt attempt = new BillingChargeAttempt();
    attempt.pgEnvironment = provenance.environment();
    attempt.pgMerchantId = provenance.merchantId();
    attempt.pgCredentialRef = provenance.credentialRef();
    attempt.invoiceId = invoiceId;
    attempt.attemptNo = attemptNo;
    attempt.pgOrderId = pgOrderId;
    attempt.idempotencyKey = idempotencyKey;
    attempt.attemptedAt = now;
    attempt.result = AttemptResult.PROCESSING;
    return attempt;
  }

  public void markSuccess(String paymentKey, Instant now) {
    markSuccess(paymentKey, null, now);
  }

  public void markSuccess(String paymentKey, String receiptUrl, Instant now) {
    this.result = AttemptResult.SUCCESS;
    this.pgTransactionId = paymentKey;
    this.pgReceiptUrl = receiptUrl;
    this.resolvedAt = now;
    this.failureCategory = null;
    this.failureReason = null;
  }

  public void markFailed(FailureCategory category, String reason, Instant now) {
    this.result = AttemptResult.FAILED;
    this.failureCategory = category;
    this.failureReason = reason;
    this.resolvedAt = now;
  }

  public void markVerifying(String paymentKey) {
    this.result = AttemptResult.VERIFYING;
    if (paymentKey != null) {
      this.pgTransactionId = paymentKey;
    }
  }

  public PgProvenance provenance() {
    return PgProvenance.of(pgEnvironment, pgMerchantId, pgCredentialRef);
  }

  public boolean isOrderNotFound() {
    return result == AttemptResult.FAILED && PaymentGateway.ORDER_NOT_FOUND.equals(failureReason);
  }

  public void resendWithNewKey(String newIdempotencyKey, Instant now) {
    resend(now);
    this.idempotencyKey = newIdempotencyKey;
  }

  public void resend(Instant now) {
    if (!isOrderNotFound()) {
      throw new IllegalStateException("only an order the gateway never received can be sent again");
    }
    this.result = AttemptResult.PROCESSING;
    this.attemptNo++;
    this.attemptedAt = now;
    this.failureCategory = null;
    this.failureReason = null;
    this.resolvedAt = null;
  }

  public boolean isInFlight() {
    return result == AttemptResult.PROCESSING || result == AttemptResult.VERIFYING;
  }
}
