package com.sairo.be.domain.migration.service;

import com.sairo.be.global.support.LogMasking;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class ExportJobScheduler implements DisposableBean {

  private final ExportGenerationService generationService;
  private final ExportScheduleRunner scheduleRunner;
  private final AtomicBoolean generating = new AtomicBoolean();
  private final ExecutorService worker =
      Executors.newSingleThreadExecutor(
          runnable -> {
            Thread thread = new Thread(runnable, "export-sweep");
            thread.setDaemon(true);
            return thread;
          });

  public ExportJobScheduler(
      ExportGenerationService generationService, ExportScheduleRunner scheduleRunner) {
    this.generationService = generationService;
    this.scheduleRunner = scheduleRunner;
  }

  @Scheduled(fixedDelayString = "PT10S")
  @SchedulerLock(name = "export-job-generate", lockAtMostFor = "PT15M", lockAtLeastFor = "PT5S")
  public void generatePending() {
    if (generating.compareAndSet(false, true)) {
      worker.execute(this::sweep);
    }
  }

  private void sweep() {
    try {
      generationService.generatePending();
    } catch (RuntimeException e) {
      log.warn(
          "대기 중인 내보내기를 처리하지 못했습니다. failureType={} sqlState={}",
          e.getClass().getSimpleName(),
          LogMasking.sqlState(e));
    } finally {
      generating.set(false);
    }
  }

  @Scheduled(fixedDelayString = "PT1M")
  @SchedulerLock(name = "export-schedule-start", lockAtMostFor = "PT5M", lockAtLeastFor = "PT5S")
  public void startScheduled() {
    scheduleRunner.startDue();
  }

  @Scheduled(fixedDelayString = "PT10M")
  @SchedulerLock(name = "export-job-purge", lockAtMostFor = "PT15M", lockAtLeastFor = "PT1M")
  public void purgeExpired() {
    scheduleRunner.stopBroken();
    generationService.purgeExpired();
  }

  @Override
  public void destroy() {
    worker.shutdown();
  }
}
