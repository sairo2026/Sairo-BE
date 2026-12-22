package com.sairo.be.domain.ops.entity;

public final class OnsiteTypes {

  private OnsiteTypes() {}

  public enum Decision {
    PROCEED,
    HOLD,
    SWITCH_TO_EVIDENCE
  }

  public enum Outcome {
    READY,
    ON_HOLD,
    SWITCHED_TO_EVIDENCE
  }

  public enum SourceType {
    SEOUL_REAL_ESTATE_PORTAL,
    NTS_BUSINESS_STATUS,
    OTHER_OFFICIAL
  }

  public enum LookupResult {
    MATCHED,
    MISMATCH,
    NOT_FOUND,
    NOT_REFLECTED,
    UNAVAILABLE
  }

  public enum BusinessStatus {
    OPERATING,
    SUSPENDED,
    CLOSED,
    UNKNOWN
  }

  public enum Basis {
    ONSITE_VISIT
  }

  public enum DesignationStatus {
    PROPOSED,
    APPROVED,
    CONSUMED,
    REVOKED
  }
}
