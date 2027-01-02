package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.request.ImportSessionRequests;
import com.sairo.be.domain.migration.dto.response.ImportSessionListResponse;
import com.sairo.be.domain.migration.dto.response.ImportSessionMappingResponse;
import com.sairo.be.domain.migration.dto.response.ImportSessionMappingResponse.Skipped;
import com.sairo.be.domain.migration.dto.response.ImportSessionNeedsCheckResponse;
import com.sairo.be.domain.migration.dto.response.ImportSessionResponse;
import com.sairo.be.domain.migration.dto.response.ImportUploadResponse;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.entity.ImportMappingVersion;
import com.sairo.be.domain.migration.entity.ImportSheetInfo;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.mapper.ImportUploadMapper;
import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportBatchRepository;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository.FileMarks;
import com.sairo.be.domain.migration.repository.ImportMappingVersionRepository;
import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import com.sairo.be.domain.migration.repository.ImportSessionRepository.Session;
import com.sairo.be.domain.migration.repository.ImportSessionRepository.Target;
import com.sairo.be.domain.migration.repository.ImportSessionRepository.Totals;
import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.AfterCommit;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Service
public class ImportSessionService {

  private static final int FILE_PAGE = 200;
  private static final int NEEDS_CHECK_FILES = 50;
  private static final int NAME_MAX = 100;
  private static final int UPLOAD_LIMIT = 20;
  private static final int WAITING_LIMIT = 20;
  private static final Duration RESTART_GUARD = Duration.ofSeconds(10);

  private final ImportGuard guard;
  private final ImportSessionRepository sessions;
  private final ImportBatchRepository batches;
  private final ImportBatchJdbcRepository batchJdbc;
  private final ImportMappingVersionRepository mappings;
  private final ImportQueryService queries;
  private final ImportSessionRunner runner;
  private final ImportUploadRepository uploads;
  private final ImportLinkJdbcRepository links;
  private final IdempotentRequests idempotentRequests;
  private final TransactionTemplate transaction;
  private final TransactionTemplate snapshot;
  private final ImportSessionPolicy policy;
  private final Clock clock;

  public ImportSessionService(
      ImportGuard guard,
      ImportSessionRepository sessions,
      ImportBatchRepository batches,
      ImportBatchJdbcRepository batchJdbc,
      ImportMappingVersionRepository mappings,
      ImportQueryService queries,
      ImportSessionRunner runner,
      ImportUploadRepository uploads,
      ImportLinkJdbcRepository links,
      IdempotentRequests idempotentRequests,
      PlatformTransactionManager transactionManager,
      ImportSessionPolicy policy,
      Clock clock) {
    this.guard = guard;
    this.sessions = sessions;
    this.batches = batches;
    this.batchJdbc = batchJdbc;
    this.mappings = mappings;
    this.queries = queries;
    this.runner = runner;
    this.uploads = uploads;
    this.links = links;
    this.idempotentRequests = idempotentRequests;
    this.transaction = new TransactionTemplate(transactionManager);
    this.snapshot = new TransactionTemplate(transactionManager);
    this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    this.snapshot.setReadOnly(true);
    this.policy = policy;
    this.clock = clock;
  }

  record Receipt(long id) {}

  public ImportSessionResponse create(StaffPrincipal principal, String name, String key) {
    policy.requireEnabled();
    long id = transaction.execute(status -> insert(principal, name, key));
    return get(principal, id);
  }

  private long insert(StaffPrincipal principal, String name, String key) {
    guard.requirePermission(principal, null);
    String trimmed = name == null || name.isBlank() ? null : name.strip();
    if (trimmed != null && trimmed.length() > NAME_MAX) {
      throw ImportRequestParser.invalid(
          "name", FieldErrorCode.OUT_OF_RANGE, NAME_MAX + "자 이하여야 합니다.");
    }
    return idempotentRequests
        .execute(
            principal,
            "import-session-create",
            key,
            JsonNodeFactory.instance.objectNode().put("name", trimmed),
            Receipt.class,
            () ->
                new Receipt(
                    sessions.insert(
                        principal.officeId(), principal.membershipId(), trimmed, clock.instant())))
        .id();
  }

  public ImportSessionListResponse list(StaffPrincipal principal, PageQuery page) {
    var result = snapshot.execute(status -> listSnapshot(principal, page));
    guard.requirePermission(principal, null);
    return result;
  }

  private ImportSessionListResponse listSnapshot(StaffPrincipal principal, PageQuery page) {
    List<Session> found =
        sessions.list(
            principal.officeId(),
            principal.role() == StaffRole.OWNER ? null : principal.membershipId(),
            page.size() + 1,
            (long) page.page() * page.size());
    List<Session> shown = found.subList(0, Math.min(page.size(), found.size()));
    List<Long> ids = shown.stream().map(Session::id).toList();
    boolean deputy = principal.role() == StaffRole.DEPUTY;
    Map<Long, Totals> totals = deputy ? sessions.totals(ids, true) : sessions.totals(ids);
    List<Long> hidden = deputy ? sessions.withContracts(ids) : List.of();
    return new ImportSessionListResponse(
        shown.stream()
            .map(
                session ->
                    view(
                        principal,
                        session,
                        hidden.contains(session.id()),
                        totals.getOrDefault(session.id(), Totals.EMPTY),
                        null,
                        null,
                        null))
            .toList(),
        page.page(),
        page.size(),
        found.size() > page.size());
  }

  public ImportSessionResponse get(StaffPrincipal principal, long sessionId) {
    return get(principal, sessionId, null);
  }

  public ImportSessionResponse get(StaffPrincipal principal, long sessionId, Long fileAfter) {
    long after = fileAfter(fileAfter);
    var result =
        snapshot.execute(status -> detail(principal, own(principal, sessionId, false), after));
    // 읽기 전용 스냅샷 이후에 회수된 권한도 실행·재시도·중단 응답에 반영한다.
    guard.requirePermission(principal, null);
    return result;
  }

  public ImportSessionNeedsCheckResponse needsCheck(
      StaffPrincipal principal, long sessionId, Long fileAfter) {
    long after = fileAfter(fileAfter);
    List<FileMarks> counted =
        snapshot.execute(
            status -> {
              own(principal, sessionId, false);
              return links.countMarkedFiles(sessionId, after, NEEDS_CHECK_FILES + 1);
            });
    guard.requirePermission(principal, null);
    List<FileMarks> page = counted.stream().limit(NEEDS_CHECK_FILES).toList();
    return new ImportSessionNeedsCheckResponse(
        page.stream()
            .filter(FileMarks::any)
            .map(
                file ->
                    new ImportSessionNeedsCheckResponse.File(
                        file.batchId(),
                        file.managerUnresolved(),
                        file.dealNotSaved(),
                        file.customerLinkRequired(),
                        file.customerNameOnly()))
            .toList(),
        counted.size() > page.size() ? page.getLast().batchId() : null);
  }

  private static long fileAfter(Long value) {
    if (value != null && value < 0) {
      throw ImportRequestParser.invalid("fileAfter", FieldErrorCode.OUT_OF_RANGE, "0 이상이어야 합니다.");
    }
    return value == null ? 0 : value;
  }

  @Transactional
  public void removeFile(StaffPrincipal principal, long sessionId, long batchId) {
    guard.requirePermission(principal, batchId);
    boolean running = own(principal, sessionId, true).running();
    ImportBatch batch = guard.lock(principal.officeId(), batchId);
    if (!Objects.equals(batch.getSessionId(), sessionId)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    if (!batch.getStatus().isEditable()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    batch.leaveSession();
    batches.saveAndFlush(batch);
    if (running && policy.continueEnabled()) {
      AfterCommit.run(() -> runner.dispatch(sessionId));
    }
  }

  public ImportSessionMappingResponse applyMapping(
      StaffPrincipal principal, long sessionId, Long sourceBatchId) {
    policy.requireEnabled();
    guard.requirePermission(principal, sourceBatchId);
    if (sourceBatchId == null) {
      throw ImportRequestParser.invalid("batchId", FieldErrorCode.REQUIRED, "필수 입력입니다.");
    }
    own(principal, sessionId, false);
    Confirmed confirmed =
        transaction.execute(status -> confirmed(principal, sessionId, sourceBatchId));
    List<Long> applied = new ArrayList<>();
    List<Skipped> skipped = new ArrayList<>();
    for (Long target : sessions.fileIds(sessionId, principal.role() == StaffRole.DEPUTY)) {
      if (target.equals(sourceBatchId)) {
        continue;
      }
      String reason =
          transaction.execute(status -> applyTo(principal, sessionId, target, confirmed));
      if (reason == null) {
        applied.add(target);
      } else {
        skipped.add(new Skipped(target, reason));
      }
    }
    guard.requirePermission(principal, sourceBatchId);
    return new ImportSessionMappingResponse(applied, skipped);
  }

  private record Confirmed(
      ImportTargetType type, long mappingId, String sourceSystem, String header) {}

  private Confirmed confirmed(StaffPrincipal principal, long sessionId, long batchId) {
    ImportBatch source = guard.lock(principal.officeId(), batchId);
    guard.requirePermission(principal, batchId);
    if (!Objects.equals(source.getSessionId(), sessionId)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    if (source.getStatus() == ImportBatchStatus.UPLOADED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    ImportMappingVersion mapping =
        mappings
            .findFirstByImportBatchIdOrderByVersionNoDesc(batchId)
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    return new Confirmed(
        source.getTargetType(),
        mapping.getId(),
        mapping.getSourceSystem(),
        headerHash(source, source.getSelectedSheetName()));
  }

  private String applyTo(
      StaffPrincipal principal, long sessionId, long batchId, Confirmed confirmed) {
    ImportBatch batch = guard.lock(principal.officeId(), batchId);
    guard.requirePermission(principal, batchId);
    if (!Objects.equals(batch.getSessionId(), sessionId)
        || !batch.getStatus().isEditable()
        || batch.getFileDeletedAt() != null
        || guard.managedBySupport(batchId)) {
      return "NOT_EDITABLE";
    }
    if (batch.getTargetType() != confirmed.type()) {
      return "TYPE_MISMATCH";
    }
    ImportSheetInfo sheet = sheet(batch, batch.getSelectedSheetName());
    if (confirmed.header() == null
        || sheet == null
        || !confirmed.header().equals(sheet.headerHash())) {
      return "HEADER_MISMATCH";
    }
    ImportMappingVersion copied =
        mappings.saveAndFlush(
            ImportMappingVersion.byMembership(
                batch,
                mappings.findMaxVersionNo(batchId) + 1,
                confirmed.sourceSystem(),
                principal.membershipId()));
    sessions.copyMapping(confirmed.mappingId(), copied.getId());
    batch.confirmMapping(confirmed.sourceSystem(), sheet.rowCount());
    batches.saveAndFlush(batch);
    return null;
  }

  public ImportSessionResponse execute(
      StaffPrincipal principal,
      long sessionId,
      Long managingMembershipId,
      List<ImportSessionRequests.File> files,
      String key) {
    return start(
        principal, sessionId, ImportSessionRepository.EXECUTE, managingMembershipId, files, key);
  }

  public ImportSessionResponse retryFailed(
      StaffPrincipal principal,
      long sessionId,
      List<ImportSessionRequests.File> files,
      String key) {
    return start(principal, sessionId, ImportSessionRepository.RETRY, null, files, key);
  }

  public ImportSessionResponse addToRun(
      StaffPrincipal principal,
      long sessionId,
      Long runGeneration,
      List<ImportSessionRequests.File> files,
      String key) {
    policy.requireContinueEnabled();
    if (runGeneration == null) {
      throw ImportRequestParser.invalid("runGeneration", FieldErrorCode.REQUIRED, "필수 입력입니다.");
    }
    SortedMap<Long, Long> versions = requireFiles(files);
    transaction.executeWithoutResult(
        status -> {
          guard.requirePermission(principal, null);
          ObjectNode body =
              JsonNodeFactory.instance
                  .objectNode()
                  .put("sessionId", sessionId)
                  .put("runGeneration", runGeneration);
          put(body, versions);
          idempotentRequests.execute(
              principal,
              "import-session-add-to-run",
              key,
              body,
              Receipt.class,
              200,
              () -> append(principal, sessionId, runGeneration, versions));
        });
    return get(principal, sessionId);
  }

  private Receipt append(
      StaffPrincipal principal,
      long sessionId,
      long runGeneration,
      SortedMap<Long, Long> versions) {
    Session session = own(principal, sessionId, true);
    if (!session.running()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (session.runGeneration() != runGeneration) {
      throw new BusinessException(ErrorCode.VERSION_CONFLICT);
    }
    if (!Objects.equals(session.runMembershipId(), principal.membershipId())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    requireRunnable(principal, sessionId, session.runMode(), versions);
    Map<Long, Long> waiting = new LinkedHashMap<>();
    sessions.queued(sessionId).forEach(file -> waiting.put(file.batchId(), file.version()));
    waiting.putAll(versions);
    List<Target> queue = new ArrayList<>();
    sessions
        .targets(sessionId, session.runMode(), List.copyOf(waiting.keySet()), false)
        .forEach(
            file -> queue.add(new Target(file.batchId(), waiting.remove(file.batchId()), true)));
    waiting.forEach((batchId, version) -> queue.add(new Target(batchId, version, true)));
    sessions.requeue(
        session,
        queue,
        session.skippedFiles().stream()
            .filter(file -> !versions.containsKey(file.batchId()))
            .toList(),
        clock.instant());
    AfterCommit.run(() -> runner.dispatch(sessionId));
    return new Receipt(sessionId);
  }

  private ImportSessionResponse start(
      StaffPrincipal principal,
      long sessionId,
      String mode,
      Long managingMembershipId,
      List<ImportSessionRequests.File> files,
      String key) {
    policy.requireEnabled();
    SortedMap<Long, Long> versions = requireFiles(files);
    transaction.executeWithoutResult(
        status -> request(principal, sessionId, mode, managingMembershipId, versions, key));
    return get(principal, sessionId);
  }

  private SortedMap<Long, Long> requireFiles(List<ImportSessionRequests.File> files) {
    if (files == null || files.isEmpty()) {
      throw ImportRequestParser.invalid("files", FieldErrorCode.REQUIRED, "실행할 파일을 하나 이상 골라 주세요.");
    }
    if (files.size() > policy.maxFiles()) {
      throw ImportRequestParser.invalid(
          "files", FieldErrorCode.OUT_OF_RANGE, "파일은 " + policy.maxFiles() + "개까지 보낼 수 있습니다.");
    }
    SortedMap<Long, Long> versions = new TreeMap<>();
    for (ImportSessionRequests.File file : files) {
      if (file == null || file.batchId() == null || file.batchId() <= 0) {
        throw ImportRequestParser.invalid(
            "files[].batchId", FieldErrorCode.INVALID_VALUE, "파일 번호가 필요합니다.");
      }
      if (file.version() == null || file.version() <= 0) {
        throw ImportRequestParser.invalid(
            "files[].version", FieldErrorCode.INVALID_VALUE, "화면에서 확인한 버전이 필요합니다.");
      }
      if (versions.put(file.batchId(), file.version()) != null) {
        throw ImportRequestParser.invalid(
            "files[].batchId", FieldErrorCode.INVALID_VALUE, "같은 파일을 두 번 보낼 수 없습니다.");
      }
    }
    return versions;
  }

  private void request(
      StaffPrincipal principal,
      long sessionId,
      String mode,
      Long managingMembershipId,
      SortedMap<Long, Long> versions,
      String key) {
    guard.requirePermission(principal, null);
    ObjectNode body =
        JsonNodeFactory.instance
            .objectNode()
            .put("sessionId", sessionId)
            .put("managingMembershipId", managingMembershipId);
    put(body, versions);
    idempotentRequests.execute(
        principal,
        "import-session-" + mode.toLowerCase(Locale.ROOT),
        key,
        body,
        Receipt.class,
        200,
        () -> begin(principal, sessionId, mode, managingMembershipId, versions));
  }

  private static void put(ObjectNode body, SortedMap<Long, Long> versions) {
    ArrayNode files = body.putArray("files");
    versions.forEach(
        (batchId, version) -> files.addObject().put("batchId", batchId).put("version", version));
  }

  record ChangedFile(long batchId, String reason) {}

  private Receipt begin(
      StaffPrincipal principal,
      long sessionId,
      String mode,
      Long managingMembershipId,
      SortedMap<Long, Long> versions) {
    if (own(principal, sessionId, true).running()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    List<Target> targets = requireRunnable(principal, sessionId, mode, versions);
    if (managingMembershipId != null
        && !sessions.approvedMember(principal.officeId(), managingMembershipId)) {
      throw ImportRequestParser.invalid(
          "managingMembershipId", FieldErrorCode.INVALID_VALUE, "담당으로 정할 수 없는 직원입니다.");
    }
    sessions.start(
        sessionId, mode, principal.membershipId(), managingMembershipId, targets, clock.instant());
    AfterCommit.run(() -> runner.dispatch(sessionId));
    return new Receipt(sessionId);
  }

  private List<Target> requireRunnable(
      StaffPrincipal principal, long sessionId, String mode, SortedMap<Long, Long> versions) {
    List<Target> targets =
        sessions.targets(
            sessionId, mode, List.copyOf(versions.keySet()), principal.role() == StaffRole.DEPUTY);
    if (targets.size() != versions.size()) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    requireUnchanged(targets, versions);
    return targets;
  }

  private static void requireUnchanged(List<Target> targets, Map<Long, Long> versions) {
    List<ChangedFile> changed = new ArrayList<>();
    boolean versionChanged = false;
    for (Target target : targets) {
      if (target.version() != versions.get(target.batchId())) {
        versionChanged = true;
        changed.add(new ChangedFile(target.batchId(), "VERSION_CHANGED"));
      } else if (!target.runnable()) {
        changed.add(new ChangedFile(target.batchId(), "NOT_RUNNABLE"));
      }
    }
    if (!changed.isEmpty()) {
      throw BusinessException.withDetails(
          versionChanged ? ErrorCode.VERSION_CONFLICT : ErrorCode.INVALID_TRANSITION,
          Map.of("changedFiles", changed));
    }
  }

  public ImportSessionResponse stop(StaffPrincipal principal, long sessionId, Long runGeneration) {
    transaction.executeWithoutResult(
        status -> {
          guard.requirePermission(principal, null);
          Session session = own(principal, sessionId, true);
          if (!session.running()) {
            throw new BusinessException(ErrorCode.INVALID_TRANSITION);
          }
          if (runGeneration == null
              ? justRestarted(session)
              : runGeneration != session.runGeneration()) {
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
          }
          sessions.stop(session, ImportSessionRunner.STOPPED, null, clock.instant());
        });
    return get(principal, sessionId);
  }

  private boolean justRestarted(Session session) {
    return session.runGeneration() > 1
        && session.runRequestedAt().isAfter(clock.instant().minus(RESTART_GUARD));
  }

  @Transactional
  public void requireRoom(StaffPrincipal principal, long sessionId) {
    if (own(principal, sessionId, true).createdByMembershipId() != principal.membershipId()) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    if (sessions.countFiles(sessionId) >= policy.maxFiles()) {
      throw SpreadsheetParser.limitExceeded(
          "sessionId", "한 묶음에는 파일을 " + policy.maxFiles() + "개까지 넣습니다.");
    }
  }

  private Session own(StaffPrincipal principal, long sessionId, boolean lock) {
    return sessions
        .find(principal.officeId(), sessionId, lock)
        .filter(
            session ->
                principal.role() == StaffRole.OWNER
                    || session.createdByMembershipId() == principal.membershipId())
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private String headerHash(ImportBatch batch, String sheetName) {
    ImportSheetInfo sheet = sheet(batch, sheetName);
    return sheet == null ? null : sheet.headerHash();
  }

  private ImportSheetInfo sheet(ImportBatch batch, String sheetName) {
    return batchJdbc.findSheets(batch.getId()).stream()
        .filter(sheet -> sheet.name().equals(sheetName))
        .findFirst()
        .orElse(null);
  }

  private ImportSessionResponse detail(StaffPrincipal principal, Session session, long fileAfter) {
    boolean deputy = principal.role() == StaffRole.DEPUTY;
    Limit limit = Limit.of(FILE_PAGE + 1);
    List<ImportBatch> found =
        deputy
            ? batches.findBySessionIdAndTargetTypeNotAndIdGreaterThanOrderById(
                session.id(), ImportTargetType.CONTRACT, fileAfter, limit)
            : batches.findBySessionIdAndIdGreaterThanOrderById(session.id(), fileAfter, limit);
    List<ImportBatch> files = found.subList(0, Math.min(FILE_PAGE, found.size()));
    Long next = found.size() > FILE_PAGE ? files.getLast().getId() : null;
    var items = queries.toItems(files);
    List<ImportSessionResponse.File> views = new ArrayList<>();
    for (int index = 0; index < files.size(); index++) {
      ImportBatch batch = files.get(index);
      views.add(
          new ImportSessionResponse.File(
              ImportBatch.UNSPECIFIED_SOURCE_SYSTEM.equals(batch.getSourceSystem())
                  ? null
                  : batch.getSourceSystem(),
              batch.getSelectedSheetName(),
              items.get(index)));
    }
    List<Long> ids = List.of(session.id());
    Totals totals =
        (deputy ? sessions.totals(ids, true) : sessions.totals(ids))
            .getOrDefault(session.id(), Totals.EMPTY);
    List<ImportUploadResponse> large =
        uploads.findBySession(session.id(), UPLOAD_LIMIT, deputy).stream()
            .map(
                upload ->
                    ImportUploadMapper.toResponse(upload, null, ImportLargeUploadPolicy.IDLE_LIMIT))
            .toList();
    boolean hidden = deputy && !sessions.withContracts(ids).isEmpty();
    return view(principal, session, hidden, totals, views, large, next);
  }

  private ImportSessionResponse view(
      StaffPrincipal principal,
      Session session,
      boolean hidden,
      Totals totals,
      List<ImportSessionResponse.File> files,
      List<ImportUploadResponse> uploads,
      Long nextFileAfter) {
    return new ImportSessionResponse(
        session.id(),
        hidden ? null : session.name(),
        session.status(),
        session.runMode(),
        session.runGeneration(),
        hidden ? null : session.stoppedReason(),
        hidden ? null : session.stoppedBatchId(),
        session.createdByMembershipId() == principal.membershipId()
            && totals.files() < policy.maxFiles(),
        TimeRules.toDisplayOffset(session.createdAt()),
        TimeRules.toDisplayOffset(session.updatedAt()),
        new ImportSessionResponse.Summary(
            totals.files(),
            totals.waitingMapping(),
            totals.ready(),
            totals.executing(),
            totals.completed(),
            totals.failed(),
            totals.cancelled(),
            totals.rows(),
            totals.succeededRows(),
            totals.failedRows(),
            totals.skippedRows()),
        files,
        uploads,
        policy.continueEnabled()
            ? session.running()
                && Objects.equals(session.runMembershipId(), principal.membershipId())
            : null,
        policy.continueEnabled() && !hidden
            ? session.skippedFiles().stream()
                .map(file -> new ImportSessionResponse.SkippedFile(file.batchId(), file.reason()))
                .toList()
            : null,
        policy.continueEnabled() && !hidden && files != null ? waitingFiles(session) : null,
        policy.maxFiles(),
        nextFileAfter);
  }

  private List<ImportSessionResponse.WaitingFile> waitingFiles(Session session) {
    if (!session.running()
        || sessions.hasExecuting(session.id())
        || sessions
            .next(session.id())
            .filter(next -> next.targetType() == ImportTargetType.CONTRACT)
            .isEmpty()) {
      return List.of();
    }
    return sessions.waitingFor(session.id(), WAITING_LIMIT).stream()
        .map(
            file ->
                new ImportSessionResponse.WaitingFile(
                    file.batchId(), file.uploadId(), file.reason()))
        .toList();
  }
}
