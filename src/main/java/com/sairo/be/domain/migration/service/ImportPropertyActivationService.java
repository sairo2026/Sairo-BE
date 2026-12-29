package com.sairo.be.domain.migration.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportPropertyActivationRepository;
import com.sairo.be.domain.migration.repository.ImportPropertyActivationRepository.Row;
import com.sairo.be.domain.property.service.PropertyCommandService;
import com.sairo.be.domain.property.service.PropertyGuard;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.PageQuery;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class ImportPropertyActivationService {
  public record Page(
      Long defaultManagingMembershipId,
      long activeCount,
      long draftCount,
      int page,
      int size,
      long totalElements,
      boolean hasNext,
      List<Row> items) {}

  public record Item(long propertyId, String status, Long version) {}

  public record Result(boolean confirmed, List<Item> items) {}

  private final ImportGuard guard;
  private final PropertyGuard properties;
  private final PropertyCommandService commands;
  private final ImportPropertyActivationRepository repository;
  private final OfficeMembershipLock officeLock;
  private final OfficeConsentRestriction consent;
  private final OfficeWriteRestriction writeRestriction;
  private final TransactionTemplate transactions;

  public ImportPropertyActivationService(
      ImportGuard guard,
      PropertyGuard properties,
      PropertyCommandService commands,
      ImportPropertyActivationRepository repository,
      OfficeMembershipLock officeLock,
      OfficeConsentRestriction consent,
      OfficeWriteRestriction writeRestriction,
      PlatformTransactionManager manager) {
    this.guard = guard;
    this.properties = properties;
    this.commands = commands;
    this.repository = repository;
    this.officeLock = officeLock;
    this.consent = consent;
    this.writeRestriction = writeRestriction;
    this.transactions = new TransactionTemplate(manager);
    this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Page list(StaffPrincipal principal, long batchId, PageQuery page) {
    long office = principal.officeId();
    ImportBatch batch = guard.find(office, batchId);
    if (batch.getTargetType() == ImportTargetType.PROPERTY && batch.getStatus().isEditable()) {
      return new Page(
          properties.approvedOwner(office), 0, 0, page.page(), page.size(), 0, false, List.of());
    }
    requireFinished(batch);
    var counts = repository.counts(office, batchId);
    long total = counts.active() + counts.drafts();
    return new Page(
        properties.approvedOwner(office),
        counts.active(),
        counts.drafts(),
        page.page(),
        page.size(),
        total,
        ((long) page.page() + 1) * page.size() < total,
        repository.list(office, batchId, page));
  }

  public Result activate(StaffPrincipal principal, long batchId, JsonNode body) {
    validate(body);
    boolean confirm = body.get("confirm").booleanValue();
    List<Item> results = new ArrayList<>();
    for (JsonNode row : body.get("items")) {
      long id = row.get("propertyId").longValue();
      try {
        results.add(
            transactions.execute(
                tx -> {
                  long office = principal.officeId();
                  requireFinished(guard.lock(office, batchId));
                  guard.requireNotManagedBySupport(batchId);
                  officeLock.lockShared(office);
                  if (!principal.membershipId().equals(properties.approvedOwner(office))) {
                    throw new BusinessException(ErrorCode.FORBIDDEN);
                  }
                  if (writeRestriction.businessDataWriteBlocked(office)) {
                    throw new BusinessException(ErrorCode.OFFICE_WRITE_RESTRICTED);
                  }
                  consent.requireWriteAllowed(office, CUSTOMER_DATA_SAVE);
                  if (!repository.contains(office, batchId, id)) {
                    return new Item(id, "RESOURCE_NOT_FOUND", null);
                  }
                  var result = commands.activateImported(principal, id, row, confirm);
                  return new Item(id, result.status(), result.version());
                }));
      } catch (BusinessException exception) {
        switch (exception.getErrorCode()) {
          case INVALID_REQUEST,
              RESOURCE_NOT_FOUND,
              VERSION_CONFLICT,
              PROPERTY_ARCHIVED,
              INCOMPLETE_FOR_ACTIVATION ->
              results.add(new Item(id, exception.getErrorCode().name(), null));
          default -> throw exception;
        }
      }
    }
    return new Result(confirm, List.copyOf(results));
  }

  private static void requireFinished(ImportBatch batch) {
    if (batch.getTargetType() != ImportTargetType.PROPERTY
        || (batch.getStatus() != ImportBatchStatus.COMPLETED
            && batch.getStatus() != ImportBatchStatus.FAILED)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private static void validate(JsonNode body) {
    if (body == null
        || !body.isObject()
        || body.size() != 2
        || !body.path("confirm").isBoolean()
        || !body.path("items").isArray()
        || body.get("items").isEmpty()
        || body.get("items").size() > 100) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    Set<Long> ids = new HashSet<>();
    Set<String> fields = Set.of("propertyId", "version", "address", "managingMembershipId");
    for (JsonNode row : body.get("items")) {
      if (!row.isObject()
          || !fields.containsAll(row.propertyNames())
          || !positive(row.get("propertyId"))
          || !positive(row.get("version"))
          || (row.hasNonNull("managingMembershipId") && !positive(row.get("managingMembershipId")))
          || (row.hasNonNull("address") && !row.get("address").isString())
          || !ids.add(row.get("propertyId").longValue())) {
        throw new BusinessException(ErrorCode.INVALID_REQUEST);
      }
    }
  }

  private static boolean positive(JsonNode node) {
    return node != null
        && node.isIntegralNumber()
        && node.canConvertToLong()
        && node.longValue() > 0;
  }
}
