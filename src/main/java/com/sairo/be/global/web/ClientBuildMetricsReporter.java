package com.sairo.be.global.web;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Comparator;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

/**
 * 외부로 열린 지표 경로가 없어 프런트 빌드별 요청 수와 정확 건수 작업 완료 수를 값이 바뀐 경우에만 로그 한 줄로 남긴다. 라벨은 8자리 16진 식별자와 고정 문구뿐이라
 * 개인정보가 없고 개수가 정해져 있다. 계수기가 인스턴스마다 따로 있고 API 슬롯은 배치가 꺼져 있어 예약 기능이 켜지지 않으므로, 예약 주석과 분산 잠금 대신 자체
 * 스케줄러로 모든 인스턴스에서 돌린다.
 */
@Profile("!migrate")
@Component
public class ClientBuildMetricsReporter {

  private static final Logger log = LoggerFactory.getLogger(ClientBuildMetricsReporter.class);
  private static final String COUNT_JOB_METER = "sairo_count_job_finished";

  private static final Duration DEFAULT_PERIOD = Duration.ofSeconds(60);

  private final MeterRegistry registry;
  private final String slot;
  private final Duration period;
  private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
  private String last = "";

  @Autowired
  public ClientBuildMetricsReporter(
      MeterRegistry registry, @Value("${sairo.db.runtime-mode:LEGACY}") String runtimeMode) {
    this(registry, runtimeMode, DEFAULT_PERIOD);
  }

  ClientBuildMetricsReporter(MeterRegistry registry, String runtimeMode, Duration period) {
    this.registry = registry;
    this.slot = slotOf(runtimeMode);
    this.period = period;
  }

  private static String slotOf(String runtimeMode) {
    String mode = runtimeMode == null ? "" : runtimeMode.strip().toUpperCase(java.util.Locale.ROOT);
    return switch (mode) {
      case "MEMBER", "OPERATOR", "LEGACY" -> mode;
      default -> "OTHER";
    };
  }

  String snapshot() {
    String builds =
        registry.find(ClientBuildMetricsFilter.METER).counters().stream()
            .sorted(Comparator.comparing(counter -> counter.getId().getTag("build")))
            .map(counter -> counter.getId().getTag("build") + "=" + (long) counter.count())
            .collect(Collectors.joining(","));
    String jobs =
        registry.find(COUNT_JOB_METER).counters().stream()
            .sorted(
                Comparator.comparing(
                    (Counter counter) ->
                        counter.getId().getTag("kind") + counter.getId().getTag("status")))
            .map(
                counter ->
                    counter.getId().getTag("kind")
                        + "/"
                        + counter.getId().getTag("status")
                        + "="
                        + (long) counter.count())
            .collect(Collectors.joining(","));
    return "slot[" + slot + "] builds[" + builds + "] countJobs[" + jobs + "]";
  }

  @PostConstruct
  void start() {
    scheduler.setThreadNamePrefix("client-build-metrics-");
    scheduler.setDaemon(true);
    scheduler.setErrorHandler(
        e -> log.warn("클라이언트 빌드 지표 기록 실패 유형={}", e.getClass().getSimpleName()));
    scheduler.initialize();
    scheduler.scheduleWithFixedDelay(this::report, java.time.Instant.now().plus(period), period);
  }

  boolean started() {
    try {
      return !scheduler.getScheduledExecutor().isShutdown();
    } catch (IllegalStateException notInitialized) {
      return false;
    }
  }

  @PreDestroy
  void stop() {
    scheduler.shutdown();
  }

  synchronized void report() {
    String current = snapshot();
    if (!current.equals(last)) {
      last = current;
      log.info("클라이언트 빌드 요청 수와 정확 건수 작업 완료 수 {}", current);
    }
  }
}
