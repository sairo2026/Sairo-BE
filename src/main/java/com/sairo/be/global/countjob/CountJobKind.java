package com.sairo.be.global.countjob;

public enum CountJobKind {
  CUSTOMER("customer"),
  PROPERTY("property");

  private final String key;

  CountJobKind(String key) {
    this.key = key;
  }

  public String key() {
    return key;
  }

  static CountJobKind fromKey(String key) {
    for (CountJobKind kind : values()) {
      if (kind.key.equals(key)) {
        return kind;
      }
    }
    return null;
  }
}
