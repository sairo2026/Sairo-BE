package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.BulkItemResult;
import com.sairo.be.domain.migration.entity.BulkJobKind;
import com.sairo.be.domain.migration.entity.BulkJobStatus;
import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.migration.repository.BulkJobRepository.NewJob;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Recipient;
import com.sairo.be.domain.migration.repository.ImportPropertyActivationRepository;
import com.sairo.be.domain.migration.repository.ImportPropertyActivationRepository.Filled;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository.Activation;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository.Child;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository.File;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository.Listed;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository.UndoItem;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository.Waiting;
import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import com.sairo.be.domain.property.service.PropertyGuard;
import com.sairo.be.domain.property.service.PropertyImportService;
import com.sairo.be.domain.property.service.PropertyQueryService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.AfterCommit;
import com.sairo.be.global.support.LogMasking;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.VersionedId;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Slf4j
@Profile("!migrate")
@Component
public class PropertyActivationProcessor {

  static final Duration WAIT_LIMIT = Duration.ofHours(72);
  static final String COMPLETED = "COMPLETED";
  static final String STOPPED = "STOPPED";
  static final String CANCELLED = "CANCELLED";
  static final String NOT_STARTED = "IMPORT_NOT_STARTED";
  static final String NOT_COMPLETED = "IMPORT_NOT_COMPLETED";
  private static final int FILE_CHUNK = 20;
  private static final int UNDO_CHUNK = 200;

  private static final class Halted extends RuntimeException {
    private final String reason;

    private Halted(String reason) {
      super(reason, null, false, false);
      this.reason = reason;
    }
  }

  private final PropertyActivationRepository repository;
  private final BulkJobRepository jobs;
  private final BulkJobRunner jobRunner;
  private final BulkJobProcessor jobProcessor;
  private final ImportPropertyActivationRepository links;
  private final PropertyImportService imported;
  private final PropertyGuard properties;
  private final PropertyQueryService queries;
  private final ImportPermissions permissions;
  private final ImportGuard importGuard;
  private final ImportWriteGate gate;
  private final OfficeWriteRestriction writeRestriction;
  private final OfficeMembershipLock officeLock;
  private final AdvisoryLock advisoryLock;
  private final NotificationPublisher notifications;
  private final ObjectMapper objectMapper;
  private final TransactionTemplate transactions;
  private final Clock clock;
  private final int partSize;

  public PropertyActivationProcessor(
      PropertyActivationRepository repository,
      BulkJobRepository jobs,
      BulkJobRunner jobRunner,
      BulkJobProcessor jobProcessor,
      ImportPropertyActivationRepository links,
      PropertyImportService imported,
      PropertyGuard properties,
      PropertyQueryService queries,
      ImportPermissions permissions,
      ImportGuard importGuard,
      ImportWriteGate gate,
      OfficeWriteRestriction writeRestriction,
      OfficeMembershipLock officeLock,
      AdvisoryLock advisoryLock,
      NotificationPublisher notifications,
      ObjectMapper objectMapper,
      PlatformTransactionManager manager,
      Clock clock,
      @Value("${sairo.property-activation.part-size:10000}") int partSize) {
    this.repository = repository;
    this.jobs = jobs;
    this.jobRunner = jobRunner;
    this.jobProcessor = jobProcessor;
    this.links = links;
    this.imported = imported;
    this.properties = properties;
    this.queries = queries;
    this.permissions = permissions;
    this.importGuard = importGuard;
    this.gate = gate;
    this.writeRestriction = writeRestriction;
    this.officeLock = officeLock;
    this.advisoryLock = advisoryLock;
    this.notifications = notifications;
    this.objectMapper = objectMapper;
    this.transactions = new TransactionTemplate(manager);
    this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.clock = clock;
    this.partSize = partSize;
  }

  void listFiles(long id, StaffPrincipal actor) {
    boolean more = true;
    while (more) {
      more =
          Boolean.TRUE.equals(
              transactions.execute(
                  tx -> {
                    Optional<Activation> found = lockActive(id);
                    if (found.isEmpty()
                        || !found.get().imported()
                        || (found.get().filesListed() && !found.get().afterImport())) {
                      return false;
                    }
                    Activation activation = found.get();
                    int listed =
                        repository.listFinishedFiles(
                            activation, actor.role() == StaffRole.OWNER, FILE_CHUNK);
                    if (listed < FILE_CHUNK && !activation.filesListed()) {
                      repository.markFilesListed(id);
                    }
                    return listed == FILE_CHUNK;
                  }));
    }
  }

  boolean advance(long id, StaffPrincipal actor) {
    try {
      return Boolean.TRUE.equals(transactions.execute(tx -> step(id, actor)));
    } catch (Halted halted) {
      stop(id, halted.reason);
      return false;
    }
  }

  void stop(long id, String reason) {
    transactions.executeWithoutResult(
        tx -> lockActive(id).ifPresent(activation -> finish(activation, STOPPED, reason)));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void cancel(long id) {
    Activation activation =
        repository.lock(id).orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (CANCELLED.equals(activation.status())) {
      return;
    }
    if (!activation.active()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    repository
        .lastChild(id)
        .flatMap(child -> jobs.lock(child.id()))
        .filter(job -> job.status().active())
        .ifPresent(job -> jobProcessor.cancel(job.id()));
    finish(activation, CANCELLED, null);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public long start(
      Activation activation,
      StaffPrincipal actor,
      Long batchId,
      Long managingMembershipId,
      List<VersionedId> targets) {
    long job =
        jobs.insert(
            new NewJob(
                activation.officeId(),
                BulkJobKind.PROPERTY_ACTIVATE,
                managingMembershipId,
                null,
                false,
                batchId,
                actor.membershipId(),
                actor.role().name()),
            targets,
            clock.instant());
    repository.attach(job, activation.id());
    AfterCommit.run(() -> jobRunner.dispatch(job));
    return job;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void startListed(
      Activation activation, StaffPrincipal actor, Long managingMembershipId, List<Listed> items) {
    long job =
        start(
            activation,
            actor,
            null,
            managingMembershipId,
            items.stream().map(item -> new VersionedId(item.id(), item.version())).toList());
    jobs.settleUnusableTargets(activation.officeId(), job, "PROPERTY", clock.instant());
    repository.addAddresses(job, items);
    repository.run(activation.id(), 0, clock.instant());
  }

  private Optional<Activation> lockActive(long id) {
    return repository.lock(id).filter(Activation::active);
  }

  private boolean step(long id, StaffPrincipal actor) {
    officeLock.lockShared(actor.officeId());
    Optional<Activation> found = lockActive(id);
    if (found.isEmpty() || found.get().undo()) {
      return false;
    }
    Activation activation = found.get();
    Optional<Child> last = repository.lastChild(id);
    if (last.isPresent() && last.get().status().active()) {
      return false;
    }
    if (last.isPresent() && !last.get().settled() && !settle(activation, last.get())) {
      return false;
    }
    requireAllowed(activation, actor);
    if (PropertyActivationRepository.ITEMS.equals(activation.scope())) {
      finish(activation, COMPLETED, null);
      return false;
    }
    advisoryLock.lockForTransaction("bulk-job:" + activation.officeId());
    if (repository.childRunningInOffice(activation.officeId())
        || jobs.countActive(activation.officeId()) >= BulkJobService.MAX_ACTIVE_PER_OFFICE) {
      repository.touch(id, clock.instant());
      return false;
    }
    if (PropertyActivationRepository.FILTER.equals(activation.scope())) {
      startFiltered(activation, actor);
      return false;
    }
    return startImported(activation, actor);
  }

  private boolean settle(Activation activation, Child child) {
    repository.settleChild(child.id());
    if (child.status() == BulkJobStatus.CANCELLED) {
      finish(activation, CANCELLED, null);
      return false;
    }
    if (child.status() != BulkJobStatus.FAILED) {
      return true;
    }
    if (BulkJobRepository.IMPORT_CANCELLED.equals(child.failureReason())
        && activation.sessionId() != null
        && child.batchId() != null) {
      repository.closeFile(activation.id(), child.batchId(), "SKIPPED");
      return true;
    }
    finish(activation, STOPPED, child.failureReason());
    return false;
  }

  private void requireAllowed(Activation activation, StaffPrincipal actor) {
    try {
      if (activation.imported()) {
        permissions.require(actor, null);
      } else {
        permissions.requireAgentOrOwner(actor);
      }
    } catch (BusinessException exception) {
      throw new Halted(BulkJobProcessor.PERMISSION_REVOKED);
    }
    try {
      gate.requireOfficeWritable(activation.officeId());
    } catch (BusinessException exception) {
      throw new Halted(exception.getErrorCode().name());
    }
  }

  private void startFiltered(Activation activation, StaffPrincipal actor) {
    PropertyListRequest filter =
        objectMapper.readValue(activation.filter(), PropertyListRequest.class);
    if (activation.total() == null) {
      repository.setTotal(activation.id(), queries.countTargets(activation.officeId(), filter));
    }
    List<VersionedId> targets =
        queries.bulkTargetsAfter(
            activation.officeId(), filter, activation.afterTargetId(), partSize);
    if (targets.isEmpty()) {
      finish(activation, COMPLETED, null);
      return;
    }
    start(activation, actor, null, manager(activation), targets);
    repository.run(activation.id(), targets.getLast().id(), clock.instant());
  }

  private boolean startImported(Activation activation, StaffPrincipal actor) {
    Optional<File> next = repository.nextFile(activation.id());
    while (next.isPresent()) {
      File file = next.get();
      List<VersionedId> targets =
          repository.drafts(activation.officeId(), file.batchId(), file.afterTargetId(), partSize);
      if (!targets.isEmpty()) {
        start(activation, actor, file.batchId(), manager(activation), targets);
        repository.startFile(activation.id(), file.batchId(), targets.getLast().id());
        repository.run(activation.id(), 0, clock.instant());
        return false;
      }
      repository.closeFile(activation.id(), file.batchId(), COMPLETED);
      next = repository.nextFile(activation.id());
    }
    return !activation.filesListed() || awaitOrFinish(activation);
  }

  private boolean awaitOrFinish(Activation activation) {
    Instant now = clock.instant();
    var files = repository.fileCounts(List.of(activation.id())).get(activation.id());
    if (activation.afterImport()) {
      Waiting waiting = repository.waiting(activation);
      if (waiting.importing()) {
        repository.await(activation.id(), null, now);
        return false;
      }
      if (waiting.unstarted()) {
        Instant since = activation.waitingSince() == null ? now : activation.waitingSince();
        if (now.isBefore(since.plus(WAIT_LIMIT))) {
          repository.await(activation.id(), since, now);
          return false;
        }
        boolean activated = files.listed() > 0;
        finish(activation, activated ? COMPLETED : STOPPED, activated ? null : NOT_STARTED);
        return false;
      }
      if (repository.hasUnlistedFile(activation)) {
        return true;
      }
    }
    if (activation.batchId() != null && repository.skipped(activation.id(), activation.batchId())) {
      finish(
          activation,
          STOPPED,
          jobs.importCancelled(activation.officeId(), activation.batchId())
              ? BulkJobRepository.IMPORT_CANCELLED
              : NOT_COMPLETED);
      return false;
    }
    finish(activation, COMPLETED, null);
    return false;
  }

  private Long manager(Activation activation) {
    return activation.managingMembershipId() != null
        ? activation.managingMembershipId()
        : properties.defaultManager(activation.officeId(), repository.importer(activation));
  }

  private void finish(Activation activation, String status, String reason) {
    repository.finish(activation.id(), status, reason, clock.instant());
    if (activation.undo()) {
      return;
    }
    repository
        .lastChild(activation.id())
        .filter(child -> !child.settled())
        .ifPresent(child -> repository.settleChild(child.id()));
    for (Recipient recipient : repository.recipients(activation.id())) {
      if (recipient.membershipId() != activation.createdByMembershipId()) {
        notifications.publishToMembership(
            recipient.membershipId(),
            new Notice(
                activation.officeId(),
                null,
                "ASSIGNEE_CHANGED",
                BulkJobProcessor.message(BulkJobKind.PROPERTY_ACTIVATE, recipient.count()),
                "NONE",
                null));
      }
    }
  }

  boolean undoChunk(Activation activation, StaffPrincipal actor) {
    List<UndoItem> items =
        activation.sourceId() == null
            ? List.of()
            : repository.undoItems(activation.sourceId(), UNDO_CHUNK);
    for (UndoItem item : items) {
      if (!undoItem(activation, actor, item)) {
        return false;
      }
    }
    if (items.size() == UNDO_CHUNK) {
      return true;
    }
    transactions.executeWithoutResult(
        tx -> lockActive(activation.id()).ifPresent(current -> finish(current, COMPLETED, null)));
    return false;
  }

  private boolean undoItem(Activation activation, StaffPrincipal actor, UndoItem item) {
    try {
      return undoing(activation, item, () -> restore(activation, actor, item));
    } catch (Halted halted) {
      stop(activation.id(), halted.reason);
      return false;
    } catch (BusinessException exception) {
      String reason =
          switch (exception.getErrorCode()) {
            case RESOURCE_NOT_FOUND, PROPERTY_ARCHIVED -> exception.getErrorCode().name();
            default -> ErrorCode.INVALID_REQUEST.name();
          };
      return undoing(activation, item, () -> reason);
    } catch (DataAccessException exception) {
      log.warn(
          "활성 등록을 되돌리지 못한 항목이 있습니다. activationId={} failureType={} sqlState={}",
          activation.id(),
          exception.getClass().getSimpleName(),
          LogMasking.sqlState(exception));
      return undoing(activation, item, () -> "TEMPORARY_ERROR");
    }
  }

  private boolean undoing(Activation activation, UndoItem item, Supplier<String> change) {
    return Boolean.TRUE.equals(
        transactions.execute(
            tx -> {
              if (item.linkBatchId() != null) {
                jobs.lockImportBatch(activation.officeId(), item.linkBatchId());
              }
              officeLock.lockShared(activation.officeId());
              if (lockActive(activation.id()).isEmpty()) {
                return false;
              }
              String outcome = change.get();
              BulkItemResult result =
                  switch (outcome) {
                    case "RESTORED" -> BulkItemResult.SUCCEEDED;
                    case "ALREADY_DRAFT" -> BulkItemResult.UNCHANGED;
                    default -> BulkItemResult.FAILED;
                  };
              repository.recordUndo(
                  activation.id(),
                  item,
                  result,
                  result == BulkItemResult.SUCCEEDED ? null : outcome,
                  clock.instant());
              return true;
            }));
  }

  private String restore(Activation activation, StaffPrincipal actor, UndoItem item) {
    try {
      if (activation.imported()) {
        permissions.require(actor, item.fileId());
      } else {
        permissions.requireAgentOrOwner(actor);
      }
    } catch (BusinessException exception) {
      throw new Halted(BulkJobProcessor.PERMISSION_REVOKED);
    }
    if (writeRestriction.businessDataWriteBlocked(activation.officeId())) {
      throw new Halted(ErrorCode.OFFICE_WRITE_RESTRICTED.name());
    }
    if (item.linkBatchId() != null && importGuard.managedBySupport(item.linkBatchId())) {
      return ErrorCode.IMPORT_MANAGED_BY_SUPPORT.name();
    }
    long office = activation.officeId();
    properties.lockProperty(office, item.propertyId());
    Optional<Filled> filled =
        item.linkId() == null
            ? Optional.empty()
            : links.findLinkedActivation(office, item.linkId(), item.propertyId());
    Long activated = filled.map(Filled::version).orElse(null);
    boolean sameRun = activated != null && activated == item.targetVersion() + 1;
    String status =
        imported
            .undoActivation(
                actor,
                item.propertyId(),
                activated == null ? 0 : activated,
                activated,
                sameRun && filled.get().untouched(),
                filled.map(Filled::fields).orElse(List.of()),
                filled.map(Filled::previousAddress).orElse(null),
                true)
            .status();
    if ("RESTORED".equals(status)) {
      links.clearLinkedActivation(office, item.linkId(), item.propertyId());
    }
    return "VERSION_CONFLICT".equals(status) ? "FOLLOW_UP_EDIT" : status;
  }
}
