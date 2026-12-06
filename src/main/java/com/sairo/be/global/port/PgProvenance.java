package com.sairo.be.global.port;

import java.util.Objects;

public record PgProvenance(PgEnvironment environment, String merchantId, String credentialRef) {

  public static final PgProvenance UNKNOWN = new PgProvenance(PgEnvironment.UNKNOWN, null, null);

  static final int MAX_LENGTH = 100;

  public PgProvenance {
    Objects.requireNonNull(environment, "environment");
    merchantId = blankToNull(merchantId);
    credentialRef = blankToNull(credentialRef);
    if (environment == PgEnvironment.UNKNOWN) {
      if (merchantId != null || credentialRef != null) {
        throw new IllegalArgumentException("UNKNOWN provenance carries no merchant or credential");
      }
    } else if (credentialRef == null) {
      throw new IllegalArgumentException("known provenance requires a credential reference");
    } else if (environment == PgEnvironment.LIVE && merchantId == null) {
      throw new IllegalArgumentException("LIVE provenance requires a merchant");
    }
    if (tooLong(merchantId) || tooLong(credentialRef)) {
      throw new IllegalArgumentException("provenance value too long");
    }
  }

  public static PgProvenance of(
      PgEnvironment environment, String merchantId, String credentialRef) {
    if (environment == null) {
      return UNKNOWN;
    }
    return new PgProvenance(environment, merchantId, credentialRef);
  }

  public boolean isKnown() {
    return environment != PgEnvironment.UNKNOWN;
  }

  public boolean isLive() {
    return environment == PgEnvironment.LIVE;
  }

  public boolean sameMerchantAs(PgProvenance other) {
    if (other == null || !isKnown() || !other.isKnown() || environment != other.environment) {
      return false;
    }
    if (merchantId != null && other.merchantId != null) {
      return merchantId.equals(other.merchantId);
    }
    return credentialRef.equals(other.credentialRef);
  }

  public PgProvenance withReportedMerchant(String reportedMerchantId) {
    String reported = blankToNull(reportedMerchantId);
    if (!isKnown() || reported == null) {
      return this;
    }
    if (merchantId == null) {
      return new PgProvenance(environment, reported, credentialRef);
    }
    return merchantId.equals(reported) ? this : null;
  }

  public boolean conflictsWithReportedMerchant(String reportedMerchantId) {
    String reported = blankToNull(reportedMerchantId);
    return reported != null && merchantId != null && !merchantId.equals(reported);
  }

  private static boolean tooLong(String value) {
    return value != null && value.length() > MAX_LENGTH;
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }
}
