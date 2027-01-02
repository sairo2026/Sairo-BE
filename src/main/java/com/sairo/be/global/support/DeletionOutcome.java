package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.util.Map;

public enum DeletionOutcome {
  DELETE,
  ARCHIVE;

  public void requireExpected(DeletionOutcome expected) {
    if (expected != null && expected != this) {
      throw BusinessException.withDetails(
          ErrorCode.VERSION_CONFLICT, Map.of("currentEffect", name()));
    }
  }
}
