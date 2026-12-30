package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AfterCommit;
import com.sairo.be.global.support.LogMasking;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class ImportRunDispatcher implements DisposableBean {

  private static final int HEARTBEAT_SECONDS = 30;

  private final ImportJobExecutor jobExecutor;
  private final ImportRunService runService;
  private final ImportBatchJdbcRepository batches;
  private final Clock clock;
  private final ApplicationEventPublisher events;
  private final Map<Long, Instant> active = new ConcurrentHashMap<>();
  private final ScheduledExecutorService heartbeat;

  public ImportRunDispatcher(
      ImportJobExecutor jobExecutor,
      ImportRunService runService,
      ImportBatchJdbcRepository batches,
      Clock clock,
      ApplicationEventPublisher events) {
    this.events = events;
    this.jobExecutor = jobExecutor;
    this.runService = runService;
    this.batches = batches;
    this.clock = clock;
    this.heartbeat =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "import-heartbeat");
              thread.setDaemon(true);
              return thread;
            });
    this.heartbeat.scheduleWithFixedDelay(
        this::beat, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
  }

  public void dispatch(
      long batchId,
      StaffPrincipal principal,
      boolean retryOnly,
      Long mappingVersionId,
      Instant generation,
      Long managingMembershipId) {
    batches.markGeneration(batchId, generation);
    AfterCommit.run(
        () -> {
          active.put(batchId, generation);
          jobExecutor.submit(
              () -> {
                try {
                  runService.run(
                      batchId,
                      principal,
                      retryOnly,
                      mappingVersionId,
                      generation,
                      managingMembershipId);
                } finally {
                  active.remove(batchId, generation);
                  announce(batchId);
                }
              });
        });
  }

  private void announce(long batchId) {
    try {
      events.publishEvent(new ImportRunFinishedEvent(batchId));
    } catch (RuntimeException exception) {
      log.warn(
          "가져오기 끝을 알리지 못했습니다. batchId={} failureType={} sqlState={}",
          batchId,
          exception.getClass().getSimpleName(),
          LogMasking.sqlState(exception));
    }
  }

  private void beat() {
    active.forEach(
        (batchId, generation) -> {
          try {
            batches.beat(batchId, generation, clock.instant());
          } catch (DataAccessException exception) {
            log.warn(
                "가져오기 진행 표시를 남기지 못했습니다. batchId={} sqlState={}",
                batchId,
                LogMasking.sqlState(exception));
          }
        });
  }

  @Override
  public void destroy() {
    heartbeat.shutdownNow();
  }
}
