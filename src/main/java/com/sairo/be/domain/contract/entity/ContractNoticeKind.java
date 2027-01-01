package com.sairo.be.domain.contract.entity;

import java.util.List;

public enum ContractNoticeKind {
  LEASE_EXPIRY(List.of(90, 30, 7), 1, 365, "leaseEndDate"),
  INTERIM(List.of(7, 1), 0, 90, null),
  BALANCE(List.of(7, 1), 0, 90, "balanceDueDate"),
  MOVE_IN(List.of(7, 1), 0, 90, "leaseStartDate");

  public static final int MAX_ITEMS = 6;

  private final List<Integer> defaultLeadDays;
  private final int minItems;
  private final int maxLeadDays;
  private final String contractDateKey;

  ContractNoticeKind(
      List<Integer> defaultLeadDays, int minItems, int maxLeadDays, String contractDateKey) {
    this.defaultLeadDays = defaultLeadDays;
    this.minItems = minItems;
    this.maxLeadDays = maxLeadDays;
    this.contractDateKey = contractDateKey;
  }

  public List<Integer> defaultLeadDays() {
    return defaultLeadDays;
  }

  public int minItems() {
    return minItems;
  }

  public int maxLeadDays() {
    return maxLeadDays;
  }

  public String contractDateKey() {
    return contractDateKey;
  }
}
