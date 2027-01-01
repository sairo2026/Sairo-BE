package com.sairo.be.domain.migration.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;

import com.sairo.be.domain.customer.service.CustomerQueryService;
import com.sairo.be.domain.migration.dto.request.BulkJobRequest;
import com.sairo.be.domain.migration.dto.request.BulkJobRequest.Selection;
import com.sairo.be.domain.migration.dto.response.BulkJobItemsResponse;
import com.sairo.be.domain.migration.dto.response.BulkJobListResponse;
import com.sairo.be.domain.migration.dto.response.BulkJobPreviewResponse;
import com.sairo.be.domain.migration.dto.response.BulkJobResponse;
import com.sairo.be.domain.migration.entity.BulkItemResult;
import com.sairo.be.domain.migration.entity.BulkJobKind;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.mapper.BulkJobMapper;
import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Job;
import com.sairo.be.domain.migration.repository.BulkJobRepository.NewJob;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Viewer;
import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import com.sairo.be.domain.property.service.PropertyGuard;
import com.sairo.be.domain.property.service.PropertyQueryService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.AfterCommit;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.VersionedId;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@Service
public class BulkJobService {

  static final int MAX_ACTIVE_PER_OFFICE = 2;
  static final int MAX_LISTED_ITEMS = 1_000;
  private static final int RETRY_AFTER_SECONDS = 30;

  private record Plan(BulkJobKind kind, Long batchId, List<VersionedId> targets, boolean listed) {}

  private final BulkJobRepository repository;
  private final BulkJobProcessor processor;
  private final BulkJobRunner runner;
  private final ImportGuard importGuard;
  private final ImportPermissions permissions;
  private final PropertyGuard propertyGuard;
  private final PropertyQueryService properties;
  private final CustomerQueryService customers;
  private final OfficeConsentRestriction consent;
  private final IdempotentRequests idempotentRequests;
  private final AdvisoryLock advisoryLock;
  private final OfficeMembershipLock officeLock;
  private final ObjectMapper objectMapper;
  private final Clock clock;
  private final int maxItems;

  public BulkJobService(
      BulkJobRepository repository,
      BulkJobProcessor processor,
      BulkJobRunner runner,
      ImportGuard importGuard,
      ImportPermissions permissions,
      PropertyGuard propertyGuard,
      PropertyQueryService properties,
      CustomerQueryService customers,
      OfficeConsentRestriction consent,
      IdempotentRequests idempotentRequests,
      AdvisoryLock advisoryLock,
      OfficeMembershipLock officeLock,
      ObjectMapper objectMapper,
      Clock clock,
      @Value("${sairo.bulk-job.max-items:50000}") int maxItems) {
    this.repository = repository;
    this.processor = processor;
    this.runner = runner;
    this.importGuard = importGuard;
    this.permissions = permissions;
    this.propertyGuard = propertyGuard;
    this.properties = properties;
    this.customers = customers;
    this.consent = consent;
    this.idempotentRequests = idempotentRequests;
    this.advisoryLock = advisoryLock;
    this.officeLock = officeLock;
    this.objectMapper = objectMapper;
    this.clock = clock;
    this.maxItems = maxItems;
  }

  @Transactional
  public BulkJobPreviewResponse preview(StaffPrincipal principal, BulkJobRequest request) {
    Plan plan = plan(principal, request);
    List<BulkJobPreviewResponse.Reason> breakdown =
        plan.kind() != BulkJobKind.PROPERTY_ACTIVATE || plan.targets().isEmpty()
            ? List.of()
            : repository
                .activationReasons(
                    principal.officeId(),
                    principal.membershipId(),
                    plan.batchId() != null,
                    plan.targets(),
                    managerAvailable(principal, request.managingMembershipId()))
                .stream()
                .map(row -> new BulkJobPreviewResponse.Reason(row.reason(), row.count()))
                .toList();
    return new BulkJobPreviewResponse(
        plan.kind().name(), plan.targets().size(), maxItems, breakdown);
  }

  @Transactional
  public BulkJobResponse create(StaffPrincipal principal, String key, BulkJobRequest request) {
    return idempotentRequests.execute(
        principal,
        "POST /api/bulk-jobs",
        key,
        objectMapper.valueToTree(request),
        BulkJobResponse.class,
        () -> doCreate(principal, request));
  }

  private BulkJobResponse doCreate(StaffPrincipal principal, BulkJobRequest request) {
    long officeId = principal.officeId();
    consent.requireWriteAllowed(officeId, CUSTOMER_DATA_SAVE);
    Plan plan = plan(principal, request);
    if (plan.targets().isEmpty()) {
      throw invalid("selection", FieldErrorCode.REQUIRED, "처리할 대상이 없습니다.");
    }
    requireSlot(officeId);
    long id =
        repository.insert(
            new NewJob(
                officeId,
                plan.kind(),
                request.managingMembershipId(),
                request.categoryId(),
                Boolean.TRUE.equals(request.onlyUnassigned()),
                plan.batchId(),
                principal.membershipId(),
                principal.role().name()),
            plan.targets(),
            clock.instant());
    if (plan.listed()) {
      repository.settleUnusableTargets(officeId, id, plan.kind().targetType(), clock.instant());
    }
    AfterCommit.run(() -> runner.dispatch(id));
    return BulkJobMapper.toResponse(repository.find(officeId, id).orElseThrow());
  }

  private boolean managerAvailable(StaffPrincipal principal, Long requested) {
    return requested != null
        || propertyGuard.canManage(principal.officeId(), principal.membershipId())
        || propertyGuard.approvedOwner(principal.officeId()) != null;
  }

  @Transactional
  public BulkJobListResponse list(StaffPrincipal principal, PageQuery page) {
    ImportPermissions.Access access = permissions.access(principal);
    List<Job> rows =
        repository.list(
            principal.officeId(),
            access.owner()
                ? null
                : new Viewer(principal.membershipId(), access.assigns(), access.imports()),
            keptSince(),
            page.size() + 1,
            (long) page.page() * page.size());
    boolean hasNext = rows.size() > page.size();
    return new BulkJobListResponse(
        rows.stream().limit(page.size()).map(BulkJobMapper::toResponse).toList(),
        page.page(),
        page.size(),
        hasNext);
  }

  @Transactional
  public BulkJobResponse get(StaffPrincipal principal, long jobId) {
    return BulkJobMapper.toResponse(visible(principal, jobId));
  }

  @Transactional
  public BulkJobItemsResponse items(
      StaffPrincipal principal, long jobId, String result, String cursor, Integer size) {
    Job job = visible(principal, jobId);
    int limit = PageQuery.of(0, size).size();
    var rows = repository.items(job, result(result), cursor(cursor), limit + 1);
    var shown = rows.stream().limit(limit).toList();
    return new BulkJobItemsResponse(
        shown.stream().map(row -> BulkJobMapper.toItem(job, row)).toList(),
        rows.size() > limit ? String.valueOf(shown.getLast().itemNo()) : null);
  }

  @Transactional
  public BulkJobResponse cancel(StaffPrincipal principal, long jobId) {
    visible(principal, jobId);
    processor.cancel(jobId);
    return get(principal, jobId);
  }

  @Transactional
  public BulkJobResponse retry(StaffPrincipal principal, long jobId) {
    long officeId = principal.officeId();
    officeLock.lockShared(officeId);
    visible(principal, jobId);
    consent.requireWriteAllowed(officeId, CUSTOMER_DATA_SAVE);
    requireSlot(officeId);
    Job job = repository.lock(jobId).filter(this::kept).orElseThrow(BulkJobService::notFound);
    if (!job.status().retryable() || !job.hasRetryableItems()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    repository.reopen(job, principal.membershipId(), principal.role().name(), clock.instant());
    AfterCommit.run(() -> runner.dispatch(jobId));
    return get(principal, jobId);
  }

  private Job visible(StaffPrincipal principal, long jobId) {
    Job found =
        repository
            .find(principal.officeId(), jobId)
            .filter(this::kept)
            .filter(
                job ->
                    principal.role() == StaffRole.OWNER
                        || principal.membershipId().equals(job.createdByMembershipId()))
            .orElseThrow(BulkJobService::notFound);
    requireAllowed(principal, found.kind(), found.sourceBatchId());
    return found;
  }

  private boolean kept(Job job) {
    return job.finishedAt() == null || !job.finishedAt().isBefore(keptSince());
  }

  private Instant keptSince() {
    return clock.instant().minus(BulkJobPurger.RETENTION);
  }

  private void requireSlot(long officeId) {
    advisoryLock.lockForTransaction("bulk-job:" + officeId);
    if (repository.countActive(officeId) >= MAX_ACTIVE_PER_OFFICE) {
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    }
  }

  private void requireAllowed(StaffPrincipal principal, BulkJobKind kind, Long batchId) {
    if (batchId != null) {
      permissions.require(principal, batchId);
    }
    if (batchId == null || kind != BulkJobKind.PROPERTY_ACTIVATE) {
      permissions.requireAgentOrOwner(principal);
    }
  }

  private Plan plan(StaffPrincipal principal, BulkJobRequest request) {
    if (request == null) {
      throw invalid("body", FieldErrorCode.REQUIRED, "요청 내용이 필요합니다.");
    }
    BulkJobKind kind = kind(request.kind());
    Selection selection = request.selection();
    if (selection == null || selection.type() == null) {
      throw invalid("selection", FieldErrorCode.REQUIRED, "대상을 선택해야 합니다.");
    }
    boolean fromBatch = "IMPORT_BATCH".equals(selection.type());
    if (fromBatch && selection.batchId() == null) {
      throw invalid("selection.batchId", FieldErrorCode.REQUIRED, "가져온 묶음이 필요합니다.");
    }
    Long batchId = fromBatch ? selection.batchId() : null;
    requireAllowed(principal, kind, batchId);
    validateOptions(principal.officeId(), kind, request);
    List<VersionedId> targets =
        switch (selection.type()) {
          case "IMPORT_BATCH" -> batchTargets(principal.officeId(), kind, batchId);
          case "FILTER" -> filterTargets(principal.officeId(), kind, selection);
          case "ITEMS" -> listedTargets(selection.items());
          default -> throw invalid("selection.type", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
        };
    if (targets.size() > maxItems) {
      throw invalid(
          "selection",
          FieldErrorCode.OUT_OF_RANGE,
          "한 번에 " + maxItems + "건까지 처리할 수 있습니다. 조건을 좁혀 주세요.");
    }
    return new Plan(kind, batchId, targets, "ITEMS".equals(selection.type()));
  }

  private void validateOptions(long officeId, BulkJobKind kind, BulkJobRequest request) {
    if (kind == BulkJobKind.PROPERTY_CATEGORY) {
      if (request.categoryId() == null) {
        throw invalid("categoryId", FieldErrorCode.REQUIRED, "카테고리를 선택해야 합니다.");
      }
      propertyGuard.requireUsableCategory(officeId, request.categoryId());
    } else if (request.categoryId() != null) {
      throw invalid("categoryId", FieldErrorCode.NOT_APPLICABLE, "이 작업에는 쓸 수 없는 값입니다.");
    }
    if (kind.assigns() && request.managingMembershipId() == null) {
      throw invalid("managingMembershipId", FieldErrorCode.REQUIRED, "담당자를 선택해야 합니다.");
    }
    if (kind == BulkJobKind.PROPERTY_CATEGORY && request.managingMembershipId() != null) {
      throw invalid("managingMembershipId", FieldErrorCode.NOT_APPLICABLE, "이 작업에는 쓸 수 없는 값입니다.");
    }
    propertyGuard.validateManagingMember(officeId, request.managingMembershipId());
    if (Boolean.TRUE.equals(request.onlyUnassigned()) && kind != BulkJobKind.PROPERTY_ASSIGN) {
      throw invalid("onlyUnassigned", FieldErrorCode.NOT_APPLICABLE, "이 작업에는 쓸 수 없는 값입니다.");
    }
  }

  private List<VersionedId> batchTargets(long officeId, BulkJobKind kind, long batchId) {
    ImportBatch batch = importGuard.find(officeId, batchId);
    if (!kind.targetType().equals(batch.getTargetType().name())
        || (batch.getStatus() != ImportBatchStatus.COMPLETED
            && batch.getStatus() != ImportBatchStatus.FAILED)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    importGuard.requireNotManagedBySupport(batchId);
    return repository.batchTargets(
        officeId, batchId, kind.targetType(), kind == BulkJobKind.PROPERTY_ACTIVATE, maxItems + 1);
  }

  private List<VersionedId> filterTargets(long officeId, BulkJobKind kind, Selection selection) {
    if (kind == BulkJobKind.CUSTOMER_ASSIGN) {
      var filter = selection.customer();
      if (filter == null) {
        throw invalid("selection.customer", FieldErrorCode.REQUIRED, "고객 조건이 필요합니다.");
      }
      rejectArchived(filter.archived());
      return customers.bulkTargets(officeId, filter.keyword(), filter.role(), false, maxItems + 1);
    }
    PropertyListRequest filter = selection.property();
    if (filter == null) {
      throw invalid("selection.property", FieldErrorCode.REQUIRED, "매물 조건이 필요합니다.");
    }
    rejectArchived(filter.archived());
    boolean activate = kind == BulkJobKind.PROPERTY_ACTIVATE;
    if (activate && "ACTIVE".equals(filter.registrationStage())) {
      return List.of();
    }
    return properties.bulkTargets(
        officeId,
        new PropertyListRequest(
            filter.keyword(),
            filter.categoryId(),
            filter.dealType(),
            filter.priceMin(),
            filter.priceMax(),
            filter.areaType(),
            filter.areaMin(),
            filter.areaMax(),
            filter.managingMembershipId(),
            activate ? "DRAFT" : filter.registrationStage(),
            false,
            null,
            filter.searchScope(),
            filter.region(),
            filter.moveInType(),
            filter.moveInBy(),
            filter.dealStatus()),
        maxItems + 1);
  }

  private static List<VersionedId> listedTargets(List<BulkJobRequest.Item> items) {
    if (items == null || items.isEmpty()) {
      throw invalid("selection.items", FieldErrorCode.REQUIRED, "대상을 선택해야 합니다.");
    }
    if (items.size() > MAX_LISTED_ITEMS) {
      throw invalid(
          "selection.items", FieldErrorCode.OUT_OF_RANGE, "직접 고른 대상은 1,000건까지 보낼 수 있습니다.");
    }
    Set<Long> ids = new HashSet<>();
    for (BulkJobRequest.Item item : items) {
      if (item == null || item.id() == null || item.version() == null || !ids.add(item.id())) {
        throw invalid(
            "selection.items", FieldErrorCode.INVALID_VALUE, "대상의 번호와 version을 중복 없이 보내야 합니다.");
      }
    }
    return items.stream().map(item -> new VersionedId(item.id(), item.version())).toList();
  }

  private static void rejectArchived(Boolean archived) {
    if (Boolean.TRUE.equals(archived)) {
      throw invalid("selection.archived", FieldErrorCode.NOT_ALLOWED, "보관한 기록은 일괄로 바꿀 수 없습니다.");
    }
  }

  private static BulkJobKind kind(String value) {
    for (BulkJobKind kind : BulkJobKind.values()) {
      if (kind.name().equals(value)) {
        return kind;
      }
    }
    throw invalid("kind", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
  }

  private static BulkItemResult result(String value) {
    if (value == null) {
      return null;
    }
    for (BulkItemResult result : BulkItemResult.values()) {
      if (result.name().equals(value)) {
        return result;
      }
    }
    throw invalid("result", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
  }

  private static int cursor(String value) {
    if (value == null || value.isBlank()) {
      return 0;
    }
    try {
      int parsed = Integer.parseInt(value);
      if (parsed >= 0) {
        return parsed;
      }
    } catch (NumberFormatException ignored) {
      throw invalid("cursor", FieldErrorCode.INVALID_FORMAT, "형식이 올바르지 않습니다.");
    }
    throw invalid("cursor", FieldErrorCode.INVALID_FORMAT, "형식이 올바르지 않습니다.");
  }

  private static BusinessException notFound() {
    return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
  }

  private static BusinessException invalid(String field, FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem(field, code, message)));
  }
}
