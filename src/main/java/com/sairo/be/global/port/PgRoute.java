package com.sairo.be.global.port;

public record PgRoute(Decision decision, PaymentGateway gateway, PgProvenance provenance) {

  public enum Decision {
    MATCHED,
    LEGACY_UNVERIFIED_READ,
    LEGACY_UNVERIFIED,
    MISMATCHED,
    LIVE_NOT_ENABLED,
    TEST_NOT_ALLOWED,
    NO_CREDENTIAL
  }

  static PgRoute blocked(Decision decision) {
    return new PgRoute(decision, null, PgProvenance.UNKNOWN);
  }

  public boolean isUsable() {
    return gateway != null;
  }

  public boolean isLegacyRead() {
    return decision == Decision.LEGACY_UNVERIFIED_READ;
  }

  public boolean needsNewPaymentMethod() {
    return decision == Decision.LEGACY_UNVERIFIED || decision == Decision.MISMATCHED;
  }
}
