package com.sairo.be.domain.office.service;

import java.time.Instant;

/** Records operator decisions in the application transaction. */
public interface InternalTestOfficeAudit {
  void insert(
      long operatorId,
      String actionType,
      String targetType,
      Long targetId,
      String detail,
      Instant now);
}
