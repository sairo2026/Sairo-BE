package com.sairo.be.global.support;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import org.slf4j.LoggerFactory;

/** SECURITY_EVENT 로거의 출력을 시험 동안 모은다. 닫으면 appender와 원래 레벨(상속 포함)을 되돌린다. */
public final class SecurityEventLogCapture implements AutoCloseable {

  private final Logger logger = (Logger) LoggerFactory.getLogger(SecurityEventLog.LOGGER_NAME);
  private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
  private final Level originalLevel = logger.getLevel();

  public SecurityEventLogCapture() {
    logger.setLevel(Level.INFO);
    appender.start();
    logger.addAppender(appender);
  }

  public List<ILoggingEvent> events() {
    return appender.list;
  }

  public List<String> lines() {
    return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
  }

  @Override
  public void close() {
    logger.detachAppender(appender);
    appender.stop();
    logger.setLevel(originalLevel);
  }
}
