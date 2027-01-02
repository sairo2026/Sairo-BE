package com.sairo.be.domain.migration.entity;

public enum BulkJobStatus {
  PENDING,
  RUNNING,
  COMPLETED,
  CANCELLED,
  FAILED;

  public boolean active() {
    return this == PENDING || this == RUNNING;
  }

  public boolean retryable() {
    return this == COMPLETED || this == FAILED;
  }
}
