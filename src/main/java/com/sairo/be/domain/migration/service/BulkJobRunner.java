package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Item;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Job;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.LogMasking;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class BulkJobRunner implements DisposableBean {

  static final Duration STALE = Duration.ofMinutes(2);
  private static final int CHUNK = 200;

  private final BulkJobRepository repository;
  private final BulkJobProcessor processor;
  private final Clock clock;
  private final ImportJobExecutor importExecutor;
  private final ExecutorService worker;

  public BulkJobRunner(
      BulkJobRepository repository,
      BulkJobProcessor processor,
      Clock clock,
      ImportJobExecutor importExecutor) {
    this.repository = repository;
    this.processor = processor;
    this.clock = clock;
    this.importExecutor = importExecutor;
    this.worker =
        Executors.newSingleThreadExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "bulk-job");
              thread.setDaemon(true);
              return thread;
            });
  }

  public void dispatch(long jobId) {
    submit(jobId, () -> start(jobId));
  }

  private void submit(long jobId, Runnable step) {
    Runnable guarded =
        () -> {
          try {
            step.run();
          } catch (RuntimeException exception) {
            log.error(
                "일괄 작업이 중단됐습니다. 잠시 뒤 이어서 처리합니다. jobId={} failureType={} sqlState={}",
                jobId,
                exception.getClass().getSimpleName(),
                LogMasking.sqlState(exception));
          }
        };
    if (importExecutor instanceof SynchronousImportJobExecutor) {
      importExecutor.submit(guarded);
    } else {
      worker.execute(guarded);
    }
  }

  private void start(long jobId) {
    Instant now = clock.instant();
    repository.claim(jobId, now, now.minus(STALE)).ifPresent(token -> runChunk(jobId, token));
  }

  private void runChunk(long jobId, int token) {
    Optional<Job> found = repository.findById(jobId);
    if (found.isEmpty() || found.get().runToken() != token) {
      return;
    }
    Job job = found.get();
    Optional<StaffPrincipal> actor = repository.findActor(job);
    if (actor.isEmpty()) {
      processor.fail(job, token, BulkJobProcessor.PERMISSION_REVOKED);
      return;
    }
    List<Item> items = repository.pendingItems(jobId, CHUNK);
    try {
      for (Item item : items) {
        if (!processor.processItem(job, actor.get(), token, item)) {
          return;
        }
      }
    } catch (IllegalStateException | IllegalArgumentException | NullPointerException exception) {
      log.error(
          "일괄 작업 처리 중 오류로 멈췄습니다. jobId={} failureType={}",
          jobId,
          exception.getClass().getSimpleName());
      processor.fail(job, token, BulkJobProcessor.INTERNAL_ERROR);
      return;
    }
    if (items.size() < CHUNK) {
      processor.complete(job, token);
      return;
    }
    submit(jobId, () -> runChunk(jobId, token));
  }

  @Override
  public void destroy() {
    worker.shutdown();
  }
}
