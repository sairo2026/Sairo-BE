package com.sairo.be.domain.home.entity;

public enum TaskSourceType {
  MANUAL,
  VISIT,
  CONTRACT_BALANCE,
  CONTRACT_MATURITY,
  CONTRACT_INTERIM,
  CONTRACT_MOVE_IN;

  public boolean isAutomatic() {
    return this != MANUAL;
  }

  public boolean isContract() {
    return this == CONTRACT_BALANCE
        || this == CONTRACT_MATURITY
        || this == CONTRACT_INTERIM
        || this == CONTRACT_MOVE_IN;
  }
}
