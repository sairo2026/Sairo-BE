package com.sairo.be.global.web;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.HistogramSnapshot;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

/** 묶음별 요청 수와 처리 시간 분위수를 값이 바뀐 경우에만 로그 한 줄로 남긴다. 라벨은 고정 묶음 이름과 read·write뿐이다. */
@Profile("!migrate")
@Component
public class RequestLatencyReporter {

  private static final Logger log = LoggerFactory.getLogger(RequestLatencyReporter.class);
  private static final Duration DEFAULT_PERIOD = Duration.ofMinutes(5);

  private final MeterRegistry registry;
  private final Duration period;
  private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
  private String last = "";

  @Autowired
  public RequestLatencyReporter(MeterRegistry registry) {
    this(registry, DEFAULT_PERIOD);
  }

  RequestLatencyReporter(MeterRegistry registry, Duration period) {
    this.registry = registry;
    this.period = period;
  }

  String snapshot() {
    return registry.find(RequestLatencyFilter.METER).timers().stream()
        .sorted(
            Comparator.comparing(
                (Timer timer) -> timer.getId().getTag("group") + timer.getId().getTag("kind")))
        .map(this::line)
        .collect(Collectors.joining(" "));
  }

  private String line(Timer timer) {
    HistogramSnapshot snapshot = timer.takeSnapshot();
    long p50 = 0;
    long p95 = 0;
    long p99 = 0;
    for (ValueAtPercentile value : snapshot.percentileValues()) {
      long millis = (long) value.value(TimeUnit.MILLISECONDS);
      if (value.percentile() == 0.5) {
        p50 = millis;
      } else if (value.percentile() == 0.95) {
        p95 = millis;
      } else if (value.percentile() == 0.99) {
        p99 = millis;
      }
    }
    return timer.getId().getTag("group")
        + "/"
        + timer.getId().getTag("kind")
        + "[n="
        + timer.count()
        + ",p50="
        + p50
        + ",p95="
        + p95
        + ",p99="
        + p99
        + ",max="
        + (long) timer.max(TimeUnit.MILLISECONDS)
        + "]";
  }

  @PostConstruct
  void start() {
    scheduler.setThreadNamePrefix("request-latency-");
    scheduler.setDaemon(true);
    scheduler.setErrorHandler(e -> log.warn("요청 지연 지표 기록 실패 유형={}", e.getClass().getSimpleName()));
    scheduler.initialize();
    scheduler.scheduleWithFixedDelay(this::report, Instant.now().plus(period), period);
  }

  @PreDestroy
  void stop() {
    scheduler.shutdown();
  }

  synchronized void report() {
    String current = snapshot();
    if (!current.isEmpty() && !current.equals(last)) {
      last = current;
      log.info("요청 묶음별 처리 시간(ms, 최근 10분 분위수) {}", current);
    }
  }
}
