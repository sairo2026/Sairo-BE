package com.sairo.be.perf;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.AppenderBase;
import com.sairo.be.global.error.GlobalExceptionHandler;
import com.sairo.be.global.error.TraceIds;
import java.sql.SQLException;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.LoggerFactory;

final class MixedFailureRecorder extends AppenderBase<ILoggingEvent> implements AutoCloseable {

  private final Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
  private final Map<String, String> failures = new ConcurrentHashMap<>();

  MixedFailureRecorder() {
    start();
    logger.addAppender(this);
  }

  @Override
  protected void append(ILoggingEvent event) {
    String traceId = event.getMDCPropertyMap().get(TraceIds.MDC_KEY);
    if (traceId != null && event.getThrowableProxy() instanceof ThrowableProxy proxy) {
      failures.put(traceId, classify(proxy.getThrowable()));
    }
  }

  String describe(String traceId) {
    if (traceId == null) {
      return "NO_TRACE_ID";
    }
    String failure = failures.remove(traceId);
    return failure == null ? "NO_MATCHING_SERVER_EXCEPTION" : failure;
  }

  static String classify(Throwable failure) {
    var types = new StringJoiner("/");
    for (int depth = 0; failure != null && depth < 8; depth++, failure = failure.getCause()) {
      types.add(failure.getClass().getSimpleName());
      if (failure instanceof SQLException sql
          && sql.getSQLState() != null
          && sql.getSQLState().matches("[A-Z0-9]{5}")) {
        types.add(sql.getSQLState());
      }
    }
    return types.toString();
  }

  @Override
  public void close() {
    logger.detachAppender(this);
    stop();
  }
}
