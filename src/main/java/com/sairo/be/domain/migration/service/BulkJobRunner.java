package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.BulkJobKind;
import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.migration.repository.BulkJobRepository.ImportLink;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Item;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Job;
import com.sairo.be.global.security.StaffPrincipal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.ApplicationEventPublisher;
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
  private final StaffWorkQueue queue;
  private final ApplicationEventPublisher events;

  public BulkJobRunner(
      BulkJobRepository repository,
      BulkJobProcessor processor,
      Clock clock,
      ImportJobExecutor importExecutor,
      ApplicationEventPublisher events) {
    this.repository = repository;
    this.processor = processor;
    this.clock = clock;
    this.events = events;
    this.queue = new StaffWorkQueue("bulk-job", importExecutor);
  }

  private final class Run implements BooleanSupplier {
    private final long jobId;
    private Integer token;
    private Long activationId;
    private Map<Long, ImportLink> importLinks;

    private Run(long jobId) {
      this.jobId = jobId;
    }

    @Override
    public boolean getAsBoolean() {
      if (token == null) {
        Instant now = clock.instant();
        token = repository.claim(jobId, now, now.minus(STALE)).orElse(null);
      }
      boolean more = token != null && runChunk(jobId, token, this);
      if (!more && activationId != null) {
        events.publishEvent(new BulkJobFinishedEvent(activationId));
      }
      return more;
    }

    private Item withImportLink(Job job, Item item) {
      if (job.kind() != BulkJobKind.PROPERTY_ACTIVATE) {
        return item;
      }
      if (importLinks == null) {
        importLinks =
            job.sourceBatchId() == null
                ? repository.importLinks(job.officeId(), jobId)
                : repository.importLinksOfBatch(job.officeId(), job.sourceBatchId());
      }
      return item.importedBy(importLinks.get(item.targetId()));
    }
  }

  public void dispatch(long jobId) {
    queue.submit(jobId, new Run(jobId));
  }

  private boolean runChunk(long jobId, int token, Run run) {
    Optional<Job> found = repository.findById(jobId);
    if (found.isEmpty() || found.get().runToken() != token) {
      return false;
    }
    Job job = found.get();
    run.activationId = job.activationId();
    Optional<StaffPrincipal> actor = repository.findActor(job);
    if (actor.isEmpty()) {
      processor.fail(job, token, BulkJobProcessor.PERMISSION_REVOKED);
      return false;
    }
    List<Item> items = repository.pendingItems(jobId, CHUNK);
    try {
      for (Item item : items) {
        if (!processor.processItem(job, actor.get(), token, run.withImportLink(job, item))) {
          return false;
        }
      }
    } catch (IllegalStateException | IllegalArgumentException | NullPointerException exception) {
      log.error(
          "일괄 작업 처리 중 오류로 멈췄습니다. jobId={} failureType={}",
          jobId,
          exception.getClass().getSimpleName());
      processor.fail(job, token, BulkJobProcessor.INTERNAL_ERROR);
      return false;
    }
    if (items.size() < CHUNK) {
      processor.complete(job, token);
      return false;
    }
    return true;
  }

  @Override
  public void destroy() {
    queue.shutdown();
  }
}
