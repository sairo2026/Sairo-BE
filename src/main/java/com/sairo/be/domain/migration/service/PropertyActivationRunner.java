package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository.Activation;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.security.StaffPrincipal;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class PropertyActivationRunner implements DisposableBean {

  private static final Duration IDLE = Duration.ofSeconds(20);
  private static final int OFFICE_LIMIT = 10;

  private final PropertyActivationRepository repository;
  private final PropertyActivationProcessor processor;
  private final ImportSupportJdbcRepository members;
  private final StaffWorkRuntime runtime;
  private final Clock clock;
  private final boolean enabled;
  private final StaffWorkQueue queue;

  public PropertyActivationRunner(
      PropertyActivationRepository repository,
      PropertyActivationProcessor processor,
      ImportSupportJdbcRepository members,
      StaffWorkRuntime runtime,
      Clock clock,
      ImportJobExecutor importExecutor,
      @Value("${sairo.property-activation.enabled:false}") boolean enabled) {
    this.repository = repository;
    this.processor = processor;
    this.members = members;
    this.runtime = runtime;
    this.clock = clock;
    this.enabled = enabled;
    this.queue = new StaffWorkQueue("property-activation", importExecutor);
  }

  @EventListener
  public void onImported(ImportRunFinishedEvent event) {
    if (enabled && runtime.canRunStaffWork()) {
      repository.waitingFor(event.batchId()).forEach(this::dispatch);
    }
  }

  @EventListener
  public void onPartFinished(BulkJobFinishedEvent event) {
    if (enabled && runtime.canRunStaffWork()) {
      dispatch(event.activationId());
      repository.queuedInOfficeOf(event.activationId(), OFFICE_LIMIT).forEach(this::dispatch);
    }
  }

  public List<Long> idle(int limit) {
    return enabled ? repository.idle(clock.instant().minus(IDLE), limit) : List.of();
  }

  public void dispatch(long id) {
    queue.submit(id, () -> step(id));
  }

  private boolean step(long id) {
    Optional<Activation> found = repository.findActive(id);
    if (found.isEmpty()) {
      return false;
    }
    Activation activation = found.get();
    Optional<StaffPrincipal> actor =
        members.findMemberPrincipal(activation.createdByMembershipId(), activation.officeId());
    if (actor.isEmpty()) {
      processor.stop(id, BulkJobProcessor.PERMISSION_REVOKED);
      return false;
    }
    try {
      if (activation.undo()) {
        return processor.undoChunk(activation, actor.get());
      }
      processor.listFiles(id, actor.get());
      return processor.advance(id, actor.get());
    } catch (BusinessException
        | IllegalStateException
        | IllegalArgumentException
        | NullPointerException exception) {
      log.error(
          "활성 등록 작업이 오류로 멈췄습니다. activationId={} failureType={}",
          id,
          exception.getClass().getSimpleName());
      processor.stop(id, BulkJobProcessor.INTERNAL_ERROR);
      return false;
    }
  }

  @Override
  public void destroy() {
    queue.shutdown();
  }
}
