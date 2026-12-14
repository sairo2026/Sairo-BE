package com.sairo.be.domain.billing.dto;

import java.time.Instant;
import java.util.UUID;

public final class WithdrawalOriginals {
  private WithdrawalOriginals() {}

  public enum Kind {
    RECEIPT,
    DECISION,
    CALENDAR,
    RETENTION_BASIS
  }

  public enum Source {
    APP_RECEIPT(Kind.RECEIPT),
    WRITTEN_EXTRACT(Kind.RECEIPT),
    SUPPORT_EXTRACT(Kind.RECEIPT),
    SERVICE_AMOUNT_SNAPSHOT(Kind.DECISION),
    APPROVED_CALENDAR_VERSION(Kind.CALENDAR),
    BUSINESS_BASIS_SNAPSHOT(Kind.RETENTION_BASIS);

    private final Kind kind;

    Source(Kind kind) {
      this.kind = kind;
    }

    public Kind kind() {
      return kind;
    }
  }

  public enum RetentionClass {
    TRANSACTION,
    COMPLAINT,
    OPERATIONAL_SHORT,
    BUSINESS_DOCUMENTED
  }

  public enum RetentionBasis {
    BUSINESS_CONTRACT,
    BUSINESS_DISPUTE,
    OTHER_OBLIGATION,
    CONSUMER_WITHDRAWAL_RECORD,
    CONSUMER_COMPLAINT_RECORD,
    CONSUMER_LIKE_WITHDRAWAL_RECORD,
    CONSUMER_LIKE_COMPLAINT_RECORD
  }

  public enum HoldReason {
    LEGAL_DISPUTE,
    REGULATORY_REQUEST
  }

  public record Original(
      UUID id,
      Kind kind,
      Source source,
      Instant occurredAt,
      Instant recordedAt,
      long recordedBy,
      String digest,
      RetentionClass retentionClass,
      Instant retentionDueAt,
      RetentionBasis retentionBasis,
      UUID retentionBasisOriginalId,
      UUID retentionScheduleId,
      Instant documentedBasisUntil) {}

  public record Sealed(Original original, String ciphertext) {}

  public record Schedule(
      UUID id,
      RetentionBasis basis,
      Kind recordKind,
      Instant anchorAt,
      int maximumDays,
      UUID basisOriginalId,
      String policyVersion,
      boolean syntheticOnly) {}
}
