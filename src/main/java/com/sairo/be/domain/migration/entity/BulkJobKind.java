package com.sairo.be.domain.migration.entity;

public enum BulkJobKind {
  PROPERTY_ACTIVATE("PROPERTY"),
  PROPERTY_ASSIGN("PROPERTY"),
  PROPERTY_CATEGORY("PROPERTY"),
  CUSTOMER_ASSIGN("CUSTOMER");

  private final String targetType;

  BulkJobKind(String targetType) {
    this.targetType = targetType;
  }

  public String targetType() {
    return targetType;
  }

  public boolean assigns() {
    return this == PROPERTY_ASSIGN || this == CUSTOMER_ASSIGN;
  }
}
