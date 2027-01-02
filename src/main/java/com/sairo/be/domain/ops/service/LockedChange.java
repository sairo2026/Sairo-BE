package com.sairo.be.domain.ops.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.TraceIds;
import com.sairo.be.global.support.LogMasking;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionTemplate;

final class LockedChange {

  private static final Logger log = LoggerFactory.getLogger(LockedChange.class);

  private LockedChange() {}

  static <L, R> R execute(
      TransactionTemplate transaction, String event, Supplier<L> lock, Function<L, R> change) {
    AtomicReference<String> disconnected = new AtomicReference<>();
    try {
      return transaction.execute(
          status -> {
            L locked;
            try {
              locked = lock.get();
            } catch (DataAccessException e) {
              String state = LogMasking.sqlState(e);
              if (state.startsWith("08") || state.startsWith("57P0")) {
                disconnected.set(state);
              }
              throw e;
            }
            return change.apply(locked);
          });
    } catch (RuntimeException e) {
      if (disconnected.get() == null) {
        throw e;
      }
      log.warn("{} traceId={} sqlState={}", event, TraceIds.currentOrNew(), disconnected.get());
      throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
    }
  }
}
