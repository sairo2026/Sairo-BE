package com.sairo.be.domain.property.entity;

public enum DealStatus {
  AVAILABLE,
  NEGOTIATING,
  COMPLETED,
  WITHDRAWN;

  public boolean open() {
    return this == AVAILABLE || this == NEGOTIATING;
  }
}
