package com.sairo.be.domain.home.entity;

public enum TaskImportance {
  HIGH,
  NORMAL,
  LOW;

  public int level() {
    return ordinal() + 1;
  }

  public static String nameOf(int level) {
    return values()[level - 1].name();
  }
}
