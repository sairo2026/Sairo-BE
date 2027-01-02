package com.sairo.be.domain.migration.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;

import com.sairo.be.domain.migration.dto.request.PropertyActivationRequest;
import com.sairo.be.domain.migration.dto.request.PropertyActivationRequest.Item;
import com.sairo.be.domain.migration.dto.request.PropertyActivationRequest.Scope;
import com.sairo.be.domain.migration.dto.response.PropertyActivationPages;
import com.sairo.be.domain.migration.dto.response.PropertyActivationResponse;
import com.sairo.be.domain.migration.dto.response.PropertyActivationResponse.Reason;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.migration.repository.BulkJobRepository.ReasonCount;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Viewer;
import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository.Activation;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository.Counts;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository.Draft;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository.FileCounts;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository.Listed;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository.NewActivation;
import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import com.sairo.be.domain.property.service.PropertyGuard;
import com.sairo.be.domain.property.service.PropertyQueryService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.AfterCommit;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.VersionedId;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@Service
public class PropertyActivationService {

  static final int MAX_ACTIVE_PER_OFFICE = 10;
  static final int MAX_LISTED_ITEMS = 10_000;
  private static final int MAX_TEXT = 500;
  private static final int PREVIEW_CHUNK = 10_000;
  private static final int RETRY_AFTER_SECONDS = 30;

  private record Target(
      String scope,
      Long sessionId,
      Long batchId,
      PropertyListRequest filter,
      List<Listed> items,
      boolean finished) {

    boolean imported() {
      return sessionId != null || batchId != null;
    }

    @Override
    public String toString() {
      return "Target[" + scope + "]";
    }
  }

  private final PropertyActivationRepository repository;
  private final PropertyActivationProcessor processor;
  private final PropertyActivationRunner runner;
  private final BulkJobRepository jobs;
  private final ImportSessionRepository sessions;
  private final ImportGuard importGuard;
  private final ImportPermissions permissions;
  private final PropertyGuard properties;
  private final PropertyQueryService queries;
  private final OfficeConsentRestriction consent;
  private final OfficeWriteRestriction writeRestriction;
  private final IdempotentRequests idempotentRequests;
  private final AdvisoryLock advisoryLock;
  private final OfficeMembershipLock officeLock;
  private final ObjectMapper objectMapper;
  private final Clock clock;
  private final boolean enabled;
  private final boolean undoEnabled;

  public PropertyActivationService(
      PropertyActivationRepository repository,
      PropertyActivationProcessor processor,
      PropertyActivationRunner runner,
      BulkJobRepository jobs,
      ImportSessionRepository sessions,
      ImportGuard importGuard,
      ImportPermissions permissions,
      PropertyGuard properties,
      PropertyQueryService queries,
      OfficeConsentRestriction consent,
      OfficeWriteRestriction writeRestriction,
      IdempotentRequests idempotentRequests,
      AdvisoryLock advisoryLock,
      OfficeMembershipLock officeLock,
      ObjectMapper objectMapper,
      Clock clock,
      @Value("${sairo.property-activation.enabled:false}") boolean enabled,
      @Value("${sairo.import.activation-undo-enabled:false}") boolean undoEnabled) {
    this.repository = repository;
    this.processor = processor;
    this.runner = runner;
    this.jobs = jobs;
    this.sessions = sessions;
    this.importGuard = importGuard;
    this.permissions = permissions;
    this.properties = properties;
    this.queries = queries;
    this.consent = consent;
    this.writeRestriction = writeRestriction;
    this.idempotentRequests = idempotentRequests;
    this.advisoryLock = advisoryLock;
    this.officeLock = officeLock;
    this.objectMapper = objectMapper;
    this.clock = clock;
    this.enabled = enabled;
    this.undoEnabled = undoEnabled;
  }

  @Transactional
  public PropertyActivationPages.Preview preview(
      StaffPrincipal principal, PropertyActivationRequest request) {
    requireEnabled();
    long office = principal.officeId();
    Target target = target(principal, request);
    Long importer = importer(principal, target);
    Long suggested = properties.defaultManager(office, importer);
    boolean available = request.managingMembershipId() != null || suggested != null;
    boolean filled = request.unresolvedManagerMembershipId() != null;
    List<Draft> found = new ArrayList<>();
    if (target.imported()) {
      found.addAll(
          repository.importedDrafts(
              office,
              principal.membershipId(),
              target.sessionId(),
              target.batchId(),
              available,
              filled));
    } else if (target.filter() != null) {
      addFiltered(found, principal, target.filter(), available, filled);
    } else {
      found.addAll(
          repository.listedDrafts(
              office,
              principal.membershipId(),
              target.items().stream().map(Listed::id).toList(),
              target.items().stream()
                  .filter(item -> item.address() != null)
                  .map(Listed::id)
                  .toList(),
              available,
              filled));
    }
    FileCounts files =
        target.imported()
            ? repository.previewFiles(office, target.sessionId(), target.batchId())
            : FileCounts.NONE;
    return new PropertyActivationPages.Preview(
        target.scope(),
        files.listed(),
        files.waiting(),
        found.stream().mapToLong(Draft::count).sum(),
        found.stream()
            .filter(draft -> "READY".equals(draft.reason()))
            .mapToLong(Draft::count)
            .sum(),
        found.stream()
            .filter(draft -> draft.managerIssue() == null)
            .mapToLong(Draft::unassigned)
            .sum(),
        found.stream().filter(draft -> draft.managerIssue() != null).mapToLong(Draft::count).sum(),
        grouped(found.stream().filter(draft -> draft.managerIssue() != null), Draft::managerIssue),
        grouped(found.stream(), Draft::reason),
        suggestion(office, suggested, importer, target.imported()),
        running(principal, target));
  }

  private void addFiltered(
      List<Draft> found,
      StaffPrincipal principal,
      PropertyListRequest filter,
      boolean available,
      boolean filled) {
    long after = 0;
    List<VersionedId> part;
    do {
      part = queries.bulkTargetsAfter(principal.officeId(), filter, after, PREVIEW_CHUNK);
      if (!part.isEmpty()) {
        found.addAll(
            repository.listedDrafts(
                principal.officeId(),
                principal.membershipId(),
                part.stream().map(VersionedId::id).toList(),
                List.of(),
                available,
                filled));
        after = part.getLast().id();
      }
    } while (part.size() == PREVIEW_CHUNK);
  }

  private static List<Reason> grouped(Stream<Draft> drafts, Function<Draft, String> key) {
    return drafts
        .collect(Collectors.groupingBy(key, TreeMap::new, Collectors.summingLong(Draft::count)))
        .entrySet()
        .stream()
        .map(entry -> new Reason(entry.getKey(), entry.getValue()))
        .toList();
  }

  private PropertyActivationPages.Manager suggestion(
      long office, Long suggested, Long importer, boolean imported) {
    if (suggested == null) {
      return null;
    }
    String basis = suggested.equals(importer) ? imported ? "IMPORTER" : "REQUESTER" : "OWNER";
    return repository
        .member(office, suggested)
        .map(member -> new PropertyActivationPages.Manager(member.id(), member.name(), basis))
        .orElse(null);
  }

  private Long importer(StaffPrincipal principal, Target target) {
    if (target.sessionId() != null) {
      return sessions
          .find(principal.officeId(), target.sessionId(), false)
          .map(ImportSessionRepository.Session::createdByMembershipId)
          .orElse(principal.membershipId());
    }
    return target.batchId() == null
        ? principal.membershipId()
        : importGuard.find(principal.officeId(), target.batchId()).getUploadedByMembershipId();
  }

  @Transactional
  public PropertyActivationResponse create(
      StaffPrincipal principal, String key, PropertyActivationRequest request) {
    requireEnabled();
    return idempotentRequests.execute(
        principal,
        "POST /api/property-activations",
        key,
        objectMapper.valueToTree(request),
        PropertyActivationResponse.class,
        () -> doCreate(principal, request));
  }

  private PropertyActivationResponse doCreate(
      StaffPrincipal principal, PropertyActivationRequest request) {
    long office = principal.officeId();
    consent.requireWriteAllowed(office, CUSTOMER_DATA_SAVE);
    officeLock.lockShared(office);
    Target target = target(principal, request);
    boolean afterImport = target.imported() && !Boolean.FALSE.equals(request.afterImport());
    if (target.imported() && !target.finished() && !afterImport) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    properties.validateManagingMember(office, request.managingMembershipId());
    properties.validateManagingMember(office, request.unresolvedManagerMembershipId());
    advisoryLock.lockForTransaction("property-activation:" + office);
    Long running = running(principal, target);
    if (running != null) {
      return view(repository.find(office, running).orElseThrow()).asAlreadyRunning();
    }
    if (repository.countActive(office) >= MAX_ACTIVE_PER_OFFICE) {
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    }
    Instant now = clock.instant();
    long id =
        repository.insert(
            new NewActivation(
                office,
                "ACTIVATE",
                target.imported() && !target.finished() ? "WAITING" : "RUNNING",
                target.scope(),
                target.sessionId(),
                target.batchId(),
                filterText(target),
                null,
                request.managingMembershipId(),
                request.unresolvedManagerMembershipId(),
                afterImport,
                principal.membershipId(),
                target.items() == null ? null : target.items().size()),
            now);
    if (target.items() != null) {
      advisoryLock.lockForTransaction("bulk-job:" + office);
      if (jobs.countActive(office) >= BulkJobService.MAX_ACTIVE_PER_OFFICE) {
        throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
      }
      Long manager =
          request.managingMembershipId() != null
              ? request.managingMembershipId()
              : properties.defaultManager(office, principal.membershipId());
      processor.startListed(
          repository.find(office, id).orElseThrow(), principal, manager, target.items());
    } else {
      AfterCommit.run(() -> runner.dispatch(id));
    }
    return view(repository.find(office, id).orElseThrow());
  }

  private String filterText(Target target) {
    return target.filter() == null ? null : objectMapper.writeValueAsString(target.filter());
  }

  private Long running(StaffPrincipal principal, Target target) {
    return repository
        .findRunning(
            principal.officeId(),
            principal.membershipId(),
            target.scope(),
            target.sessionId(),
            target.batchId(),
            filterText(target))
        .orElse(null);
  }

  @Transactional
  public PropertyActivationPages.Activations list(
      StaffPrincipal principal, Long sessionId, Long batchId, PageQuery page) {
    requireEnabled();
    ImportPermissions.Access access = permissions.access(principal);
    List<Activation> rows =
        repository.list(
            principal.officeId(),
            access.owner()
                ? null
                : new Viewer(principal.membershipId(), access.assigns(), access.imports()),
            sessionId,
            batchId,
            keptSince(),
            page.size() + 1,
            (long) page.page() * page.size());
    boolean hasNext = rows.size() > page.size();
    return new PropertyActivationPages.Activations(
        views(principal.officeId(), rows.stream().limit(page.size()).toList()),
        page.page(),
        page.size(),
        hasNext);
  }

  @Transactional
  public PropertyActivationResponse get(StaffPrincipal principal, long id) {
    return view(visible(principal, id));
  }

  @Transactional
  public PropertyActivationPages.Files files(StaffPrincipal principal, long id, PageQuery page) {
    Activation activation = visible(principal, id);
    var rows =
        activation.imported()
            ? repository.files(activation, page.size() + 1, (long) page.page() * page.size())
            : List.<PropertyActivationRepository.FileRow>of();
    var shown = rows.stream().limit(page.size()).toList();
    Map<Long, List<ReasonCount>> reasons =
        repository.fileReasons(
            id, shown.stream().map(PropertyActivationRepository.FileRow::batchId).toList());
    return new PropertyActivationPages.Files(
        shown.stream()
            .map(
                row -> {
                  long processed = row.succeeded() + row.unchanged() + row.failed();
                  return new PropertyActivationPages.File(
                      row.batchId(),
                      row.name(),
                      row.status(),
                      Math.max(row.total(), processed),
                      processed,
                      row.succeeded(),
                      row.unchanged(),
                      row.failed(),
                      reasons(reasons.get(row.batchId())));
                })
            .toList(),
        page.page(),
        page.size(),
        rows.size() > page.size());
  }

  @Transactional
  public PropertyActivationPages.Items items(
      StaffPrincipal principal,
      long id,
      String result,
      String reason,
      Long batchId,
      String cursor,
      Integer size) {
    Activation activation = visible(principal, id);
    int limit = PageQuery.of(0, size).size();
    long[] after = cursor(cursor);
    var rows =
        activation.undo() && activation.sourceId() == null
            ? List.<PropertyActivationRepository.ItemRow>of()
            : repository.items(
                activation,
                BulkJobService.result(result),
                reason == null || reason.isBlank() ? null : reason,
                batchId,
                after[0],
                (int) after[1],
                limit + 1);
    var shown = rows.stream().limit(limit).toList();
    return new PropertyActivationPages.Items(
        shown.stream()
            .map(
                row ->
                    new PropertyActivationPages.ItemResult(
                        row.propertyId(),
                        row.name(),
                        row.batchId(),
                        row.version(),
                        row.result(),
                        row.reason()))
            .toList(),
        rows.size() > limit ? shown.getLast().jobId() + "-" + shown.getLast().itemNo() : null);
  }

  @Transactional
  public PropertyActivationResponse cancel(StaffPrincipal principal, long id) {
    requireEnabled();
    officeLock.lockShared(principal.officeId());
    visible(principal, id);
    processor.cancel(id);
    return get(principal, id);
  }

  @Transactional
  public PropertyActivationResponse undo(StaffPrincipal principal, long id) {
    requireEnabled();
    if (!undoEnabled) {
      throw notFound();
    }
    long office = principal.officeId();
    officeLock.lockShared(office);
    Activation source = visible(principal, id);
    if (writeRestriction.businessDataWriteBlocked(office)) {
      throw new BusinessException(ErrorCode.OFFICE_WRITE_RESTRICTED);
    }
    advisoryLock.lockForTransaction("property-activation:" + office);
    var running = repository.findRunningUndo(id);
    if (running.isPresent()) {
      return view(repository.find(office, running.get()).orElseThrow()).asAlreadyRunning();
    }
    long total = source.undo() || source.active() ? 0 : repository.countUndoable(id);
    if (total == 0) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (repository.countActive(office) >= MAX_ACTIVE_PER_OFFICE) {
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    }
    long undo =
        repository.insert(
            new NewActivation(
                office,
                "UNDO",
                "RUNNING",
                source.scope(),
                source.sessionId(),
                source.batchId(),
                null,
                id,
                null,
                null,
                false,
                principal.membershipId(),
                Math.toIntExact(total)),
            clock.instant());
    repository.prepareUndo(undo, id);
    repository.run(undo, 0, clock.instant());
    AfterCommit.run(() -> runner.dispatch(undo));
    return view(repository.find(office, undo).orElseThrow());
  }

  private Activation visible(StaffPrincipal principal, long id) {
    requireEnabled();
    Activation found =
        repository
            .find(principal.officeId(), id)
            .filter(
                activation -> activation.active() || !activation.finishedAt().isBefore(keptSince()))
            .filter(
                activation ->
                    principal.role() == StaffRole.OWNER
                        || repository.mine(id, principal.membershipId()))
            .orElseThrow(PropertyActivationService::notFound);
    if (found.imported()) {
      permissions.require(principal, null);
    } else {
      permissions.requireAgentOrOwner(principal);
    }
    return found;
  }

  private Instant keptSince() {
    return clock.instant().minus(BulkJobPurger.RETENTION);
  }

  private PropertyActivationResponse view(Activation activation) {
    return views(activation.officeId(), List.of(activation)).getFirst();
  }

  private List<PropertyActivationResponse> views(long office, List<Activation> rows) {
    List<Long> ids = rows.stream().map(Activation::id).toList();
    Map<Long, Counts> counts = repository.counts(ids);
    Map<Long, FileCounts> files = repository.fileCounts(ids);
    Map<Long, List<ReasonCount>> reasons = repository.reasons(ids);
    boolean undoable =
        undoEnabled && !rows.isEmpty() && !writeRestriction.businessDataWriteBlocked(office);
    return rows.stream()
        .map(
            row ->
                view(
                    row,
                    counts.getOrDefault(row.id(), Counts.NONE),
                    files.getOrDefault(row.id(), FileCounts.NONE),
                    reasons(reasons.get(row.id())),
                    undoable))
        .toList();
  }

  private static PropertyActivationResponse view(
      Activation row, Counts jobs, FileCounts files, List<Reason> reasons, boolean undoEnabled) {
    long succeeded = row.succeeded() + jobs.succeeded();
    long unchanged = row.unchanged() + jobs.unchanged();
    long failed = reasons.stream().mapToLong(Reason::count).sum();
    long processed = succeeded + unchanged + failed;
    Long total = total(row, files);
    if (total != null) {
      total = Math.max(total, processed);
    }
    Instant waitingUntil =
        row.waitingSince() == null
            ? null
            : row.waitingSince().plus(PropertyActivationProcessor.WAIT_LIMIT);
    return new PropertyActivationResponse(
        row.id(),
        row.kind(),
        row.status(),
        row.stopReason(),
        row.scope(),
        row.sessionId(),
        row.batchId(),
        row.sourceId(),
        row.managingMembershipId(),
        row.unresolvedManagerId(),
        row.afterImport(),
        files.listed() + files.waiting(),
        files.finished(),
        files.waiting(),
        files.added(),
        total,
        processed,
        total == null ? null : total - processed,
        succeeded,
        unchanged,
        failed,
        reasons,
        row.active(),
        undoEnabled && !row.undo() && !row.active() && succeeded > 0,
        false,
        row.createdByMembershipId(),
        TimeRules.toDisplayOffset(row.createdAt()),
        TimeRules.toDisplayOffset(row.startedAt()),
        TimeRules.toDisplayOffset(row.finishedAt()),
        TimeRules.toDisplayOffset(waitingUntil));
  }

  private static Long total(Activation row, FileCounts files) {
    if (row.total() != null) {
      return Long.valueOf(row.total());
    }
    if (!row.imported()) {
      return row.active() ? null : 0L;
    }
    return files.listed() > 0 || !row.active() ? files.total() : null;
  }

  private static List<Reason> reasons(List<ReasonCount> counts) {
    return counts == null
        ? List.of()
        : counts.stream().map(count -> new Reason(count.reason(), count.count())).toList();
  }

  private Target target(StaffPrincipal principal, PropertyActivationRequest request) {
    if (request == null || request.scope() == null || request.scope().type() == null) {
      throw BulkJobService.invalid("scope", FieldErrorCode.REQUIRED, "대상을 선택해야 합니다.");
    }
    Scope scope = request.scope();
    return switch (scope.type()) {
      case PropertyActivationRepository.SESSION -> sessionTarget(principal, scope.sessionId());
      case PropertyActivationRepository.BATCH -> batchTarget(principal, scope.batchId());
      case PropertyActivationRepository.FILTER -> filterTarget(principal, scope.property());
      case PropertyActivationRepository.ITEMS -> {
        permissions.requireAgentOrOwner(principal);
        yield new Target(scope.type(), null, null, null, listed(scope.items()), true);
      }
      default ->
          throw BulkJobService.invalid("scope.type", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    };
  }

  private Target sessionTarget(StaffPrincipal principal, Long sessionId) {
    if (sessionId == null) {
      throw BulkJobService.invalid("scope.sessionId", FieldErrorCode.REQUIRED, "가져오기 묶음이 필요합니다.");
    }
    permissions.require(principal, null);
    sessions
        .find(principal.officeId(), sessionId, false)
        .filter(
            session ->
                principal.role() == StaffRole.OWNER
                    || session.createdByMembershipId() == principal.membershipId())
        .orElseThrow(PropertyActivationService::notFound);
    return new Target(
        PropertyActivationRepository.SESSION,
        sessionId,
        null,
        null,
        null,
        repository.hasFinishedFile(principal.officeId(), sessionId));
  }

  private Target batchTarget(StaffPrincipal principal, Long batchId) {
    if (batchId == null) {
      throw BulkJobService.invalid("scope.batchId", FieldErrorCode.REQUIRED, "가져온 파일이 필요합니다.");
    }
    permissions.require(principal, batchId);
    ImportBatch batch = importGuard.find(principal.officeId(), batchId);
    if (batch.getTargetType() != ImportTargetType.PROPERTY
        || batch.getStatus() == ImportBatchStatus.CANCELLED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    importGuard.requireNotManagedBySupport(batchId);
    return new Target(
        PropertyActivationRepository.BATCH,
        null,
        batchId,
        null,
        null,
        batch.getStatus() == ImportBatchStatus.COMPLETED
            || batch.getStatus() == ImportBatchStatus.FAILED);
  }

  private Target filterTarget(StaffPrincipal principal, PropertyListRequest filter) {
    permissions.requireAgentOrOwner(principal);
    if (filter == null) {
      throw BulkJobService.invalid("scope.property", FieldErrorCode.REQUIRED, "매물 조건이 필요합니다.");
    }
    BulkJobService.rejectArchived(filter.archived());
    if ("ACTIVE".equals(filter.registrationStage())) {
      throw BulkJobService.invalid(
          "scope.property.registrationStage", FieldErrorCode.NOT_ALLOWED, "이미 활성인 매물은 고를 수 없습니다.");
    }
    PropertyListRequest drafts = BulkJobService.inStage(filter, "DRAFT");
    queries.bulkTargetsAfter(principal.officeId(), drafts, 0, 1);
    return new Target(PropertyActivationRepository.FILTER, null, null, drafts, null, true);
  }

  private static List<Listed> listed(List<Item> items) {
    if (items == null || items.isEmpty()) {
      throw BulkJobService.invalid("scope.items", FieldErrorCode.REQUIRED, "대상을 선택해야 합니다.");
    }
    if (items.size() > MAX_LISTED_ITEMS) {
      throw BulkJobService.invalid(
          "scope.items", FieldErrorCode.OUT_OF_RANGE, "직접 고른 대상은 10,000건까지 보낼 수 있습니다.");
    }
    Set<Long> ids = new HashSet<>();
    List<Listed> listed = new ArrayList<>();
    for (Item item : items) {
      if (item == null
          || item.propertyId() == null
          || item.version() == null
          || !ids.add(item.propertyId())
          || tooLong(item.address())
          || tooLong(item.duplicateOverrideReason())) {
        throw BulkJobService.invalid(
            "scope.items", FieldErrorCode.INVALID_VALUE, "대상의 번호와 version을 중복 없이 보내야 합니다.");
      }
      String address = item.address() == null || item.address().isBlank() ? null : item.address();
      listed.add(
          new Listed(item.propertyId(), item.version(), address, item.duplicateOverrideReason()));
    }
    return listed;
  }

  private static boolean tooLong(String value) {
    return value != null && value.length() > MAX_TEXT;
  }

  private static long[] cursor(String value) {
    if (value == null || value.isBlank()) {
      return new long[2];
    }
    if (!value.matches("[0-9]{1,18}-[0-9]{1,9}")) {
      throw BulkJobService.invalid("cursor", FieldErrorCode.INVALID_FORMAT, "형식이 올바르지 않습니다.");
    }
    int split = value.indexOf('-');
    return new long[] {
      Long.parseLong(value.substring(0, split)), Long.parseLong(value.substring(split + 1))
    };
  }

  private void requireEnabled() {
    if (!enabled) {
      throw notFound();
    }
  }

  private static BusinessException notFound() {
    return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
  }
}
