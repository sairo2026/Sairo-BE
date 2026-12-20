package com.sairo.be.global.web;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Comparator;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 외부로 열린 지표 경로가 없어 프런트 빌드별 요청 수와 정확 건수 작업 완료 수를 값이 바뀐 경우에만 로그 한 줄로 남긴다. 라벨은 8자리 16진 식별자와 고정 문구뿐이라
 * 개인정보가 없고 개수가 정해져 있다.
 */
@Profile("!migrate")
@Component
public class ClientBuildMetricsReporter {

  private static final Logger log = LoggerFactory.getLogger(ClientBuildMetricsReporter.class);
  private static final String COUNT_JOB_METER = "sairo_count_job_finished";

  private final MeterRegistry registry;
  private String last = "";

  public ClientBuildMetricsReporter(MeterRegistry registry) {
    this.registry = registry;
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
    return "builds[" + builds + "] countJobs[" + jobs + "]";
  }

  @Scheduled(fixedDelayString = "PT60S", initialDelayString = "PT60S")
  public synchronized void report() {
    String current = snapshot();
    if (!current.equals(last)) {
      last = current;
      log.info("클라이언트 빌드 요청 수와 정확 건수 작업 완료 수 {}", current);
    }
  }
}
