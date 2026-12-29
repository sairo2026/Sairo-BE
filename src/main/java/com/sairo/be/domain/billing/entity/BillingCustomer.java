package com.sairo.be.domain.billing.entity;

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
import java.time.temporal.ChronoUnit;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "billing_customer")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class BillingCustomer {

  public static final Instant LAST_FOUR_TRUSTED_SINCE = Instant.parse("2026-12-24T00:00:00+09:00");

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(name = "office_id", nullable = false, updatable = false)
  private Long officeId;

  @Column(name = "toss_customer_key", nullable = false, length = 100)
  private String tossCustomerKey;

  @Column(name = "customer_key_issued_at")
  private Instant customerKeyIssuedAt;

  @Column(name = "customer_key_expires_at")
  private Instant customerKeyExpiresAt;

  @Column(name = "billing_key_encrypted", columnDefinition = "text")
  private String billingKeyEncrypted;

  @Column(name = "billing_key_registered_at")
  private Instant billingKeyRegisteredAt;

  @Column(name = "card_issuer", length = 50)
  private String cardIssuer;

  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(name = "card_last4", length = 4)
  private String cardLast4;

  @Column(name = "previous_billing_key_encrypted", columnDefinition = "text")
  private String previousBillingKeyEncrypted;

  @Column(name = "replaced_at")
  private Instant replacedAt;

  @Enumerated(EnumType.STRING)
  @Column(name = "billing_key_pg_environment", nullable = false, length = 10)
  private PgEnvironment billingKeyPgEnvironment = PgEnvironment.UNKNOWN;

  @Column(name = "billing_key_pg_merchant_id", length = 100)
  private String billingKeyPgMerchantId;

  @Column(name = "billing_key_pg_credential_ref", length = 100)
  private String billingKeyPgCredentialRef;

  public static BillingCustomer open(
      Long officeId, String customerKey, Instant issuedAt, Instant expiresAt) {
    BillingCustomer customer = new BillingCustomer();
    customer.officeId = officeId;
    customer.tossCustomerKey = customerKey;
    customer.customerKeyIssuedAt = issuedAt;
    customer.customerKeyExpiresAt = expiresAt;
    return customer;
  }

  public boolean hasBillingKey() {
    return billingKeyEncrypted != null;
  }

  public String trustedLastFour() {
    return trustedLastFour(cardLast4, billingKeyRegisteredAt);
  }

  public static String trustedLastFour(String storedLast4, Instant registeredAt) {
    return registeredAt == null || registeredAt.isBefore(LAST_FOUR_TRUSTED_SINCE)
        ? null
        : fullLastFour(storedLast4);
  }

  public static String fullLastFour(String storedLast4) {
    return storedLast4 != null && storedLast4.matches("[0-9]{4}") ? storedLast4 : null;
  }

  public void refreshKeyWindow(Instant issuedAt, Instant expiresAt) {
    this.customerKeyIssuedAt = issuedAt;
    this.customerKeyExpiresAt = expiresAt;
  }

  public void rotateCustomerKey(String customerKey, Instant issuedAt, Instant expiresAt) {
    this.tossCustomerKey = customerKey;
    refreshKeyWindow(issuedAt, expiresAt);
  }

  public boolean isKeyWindowOpen(Instant now) {
    return customerKeyExpiresAt != null && customerKeyExpiresAt.isAfter(now);
  }

  public PgProvenance billingKeyProvenance() {
    return PgProvenance.of(
        billingKeyPgEnvironment, billingKeyPgMerchantId, billingKeyPgCredentialRef);
  }

  public void registerBillingKey(
      String encryptedKey,
      String issuer,
      String last4,
      Instant registeredAt,
      PgProvenance provenance) {
    if (provenance == null || !provenance.isKnown()) {
      throw new IllegalArgumentException("a new billing key requires a known provenance");
    }
    if (billingKeyEncrypted != null) {
      this.previousBillingKeyEncrypted = billingKeyEncrypted;
      this.replacedAt = registeredAt;
    }
    this.billingKeyEncrypted = encryptedKey;
    Instant registration = registeredAt.truncatedTo(ChronoUnit.MICROS);
    this.billingKeyRegisteredAt =
        billingKeyRegisteredAt != null && !registration.isAfter(billingKeyRegisteredAt)
            ? billingKeyRegisteredAt.plus(1, ChronoUnit.MICROS)
            : registration;
    this.cardIssuer = issuer;
    this.cardLast4 = last4;
    this.customerKeyIssuedAt = null;
    this.customerKeyExpiresAt = null;
    applyProvenance(provenance);
  }

  /**
   * 결제대행사에서 지운 이전 빌링키 암호문을 비운다. 그사이 다른 교체가 끼어들어 이전 키 자리가 다른 키로 바뀌었으면 그 키는 아직 지우지 않았으므로 그대로 둔다. 교체
   * 시각은 이력으로 남긴다.
   */
  public void forgetPreviousBillingKey(String deletedEncryptedKey) {
    if (deletedEncryptedKey != null && deletedEncryptedKey.equals(previousBillingKeyEncrypted)) {
      this.previousBillingKeyEncrypted = null;
    }
  }

  public void clearBillingKey(Instant now) {
    this.previousBillingKeyEncrypted = billingKeyEncrypted;
    this.replacedAt = now;
    this.billingKeyEncrypted = null;
    this.billingKeyRegisteredAt = null;
    this.cardIssuer = null;
    this.cardLast4 = null;
    applyProvenance(PgProvenance.UNKNOWN);
  }

  private void applyProvenance(PgProvenance provenance) {
    this.billingKeyPgEnvironment = provenance.environment();
    this.billingKeyPgMerchantId = provenance.merchantId();
    this.billingKeyPgCredentialRef = provenance.credentialRef();
  }
}
