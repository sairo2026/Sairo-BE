package com.sairo.be.global.web;

import java.lang.management.CompilationMXBean;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
@ConditionalOnProperty(name = "sairo.warmup.enabled", havingValue = "true", matchIfMissing = true)
public class CompilationSettleRunner implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(CompilationSettleRunner.class);
  private static final long STEP_MILLIS = 250;
  private static final long QUIET_MILLIS = 25;
  private static final int QUIET_STEPS = 3;

  private final ApplicationContext context;
  private final String runtimeMode;
  private final Duration limit;

  public CompilationSettleRunner(
      ApplicationContext context,
      @Value("${sairo.db.runtime-mode:LEGACY}") String runtimeMode,
      @Value("${sairo.warmup.settle:PT5S}") Duration limit) {
    this.context = context;
    this.runtimeMode = runtimeMode;
    this.limit = limit;
  }

  @Override
  public void run(ApplicationArguments args) {
    CompilationMXBean compilation = ManagementFactory.getCompilationMXBean();
    if (limit.isZero()
        || "OPERATOR".equalsIgnoreCase(runtimeMode.strip())
        || !(context instanceof WebServerApplicationContext web)
        || web.getWebServer() == null
        || compilation == null
        || !compilation.isCompilationTimeMonitoringSupported()) {
      return;
    }
    long started = System.nanoTime();
    try {
      boolean quiet = await(compilation::getTotalCompilationTime);
      log.info(
          "예열 뒤 컴파일 대기: {}, {}ms",
          quiet ? "끝남" : "시간 제한",
          Duration.ofNanos(System.nanoTime() - started).toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  boolean await(LongSupplier compiledMillis) throws InterruptedException {
    long deadline = System.nanoTime() + limit.toNanos();
    long before = compiledMillis.getAsLong();
    int quiet = 0;
    while (System.nanoTime() < deadline) {
      Thread.sleep(STEP_MILLIS);
      long after = compiledMillis.getAsLong();
      quiet = after - before <= QUIET_MILLIS ? quiet + 1 : 0;
      if (quiet == QUIET_STEPS) {
        return true;
      }
      before = after;
    }
    return false;
  }
}
