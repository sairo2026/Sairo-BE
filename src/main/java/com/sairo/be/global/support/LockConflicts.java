package com.sairo.be.global.support;

import java.sql.SQLException;
import java.util.Set;

public final class LockConflicts {

  private static final Set<String> SQL_STATES = Set.of("40P01", "55P03");
  private static final int MAX_CAUSE_DEPTH = 32;

  private LockConflicts() {}

  public static boolean isLockConflict(Throwable failure) {
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (cause instanceof SQLException sql
          && sql.getSQLState() != null
          && SQL_STATES.contains(sql.getSQLState())) {
        return true;
      }
      cause = cause.getCause();
    }
    return false;
  }
}
