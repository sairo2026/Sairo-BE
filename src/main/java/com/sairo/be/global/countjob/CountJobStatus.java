package com.sairo.be.global.countjob;

public enum CountJobStatus {
  RUNNING,
  SUCCEEDED,
  FAILED,
  CANCELED,
  EXPIRED;

  public boolean terminal() {
    return this != RUNNING;
  }
}
