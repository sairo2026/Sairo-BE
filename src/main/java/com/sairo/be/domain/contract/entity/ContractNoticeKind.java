package com.sairo.be.domain.contract.entity;

import java.util.List;

public enum ContractNoticeKind {
  LEASE_EXPIRY(List.of(90, 30, 7), 1, 365),
  INTERIM(List.of(7, 1), 0, 90),
  BALANCE(List.of(7, 1), 0, 90),
  MOVE_IN(List.of(7, 1), 0, 90);

  public static final int MAX_ITEMS = 6;

  private final List<Integer> defaultLeadDays;
  private final int minItems;
  private final int maxLeadDays;

  ContractNoticeKind(List<Integer> defaultLeadDays, int minItems, int maxLeadDays) {
    this.defaultLeadDays = defaultLeadDays;
    this.minItems = minItems;
    this.maxLeadDays = maxLeadDays;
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
}
