package com.sairo.be.domain.migration.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportPropertyActivationRepository;
import com.sairo.be.domain.migration.repository.ImportPropertyActivationRepository.Filled;
import com.sairo.be.domain.migration.repository.ImportPropertyActivationRepository.Row;
import com.sairo.be.domain.property.service.PropertyCommandService;
import com.sairo.be.domain.property.service.PropertyCommandService.Activation;
import com.sairo.be.domain.property.service.PropertyGuard;
import com.sairo.be.domain.property.service.PropertyImportService;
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
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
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

  public record Item(long propertyId, String status, Long version, String reason) {}

  public record Result(boolean confirmed, List<Item> items) {}

  private static final Set<String> ACTIVATION_FIELDS =
      Set.of("propertyId", "version", "address", "managingMembershipId", "duplicateOverrideReason");
  private static final Set<String> UNDO_FIELDS = Set.of("propertyId", "version");

  private final ImportGuard guard;
  private final PropertyGuard properties;
  private final PropertyCommandService commands;
  private final PropertyImportService imported;
  private final ImportPropertyActivationRepository repository;
  private final OfficeMembershipLock officeLock;
  private final OfficeConsentRestriction consent;
  private final OfficeWriteRestriction writeRestriction;
  private final TransactionTemplate transactions;
  private final boolean undoEnabled;

  public ImportPropertyActivationService(
      ImportGuard guard,
      PropertyGuard properties,
      PropertyCommandService commands,
      PropertyImportService imported,
      ImportPropertyActivationRepository repository,
      OfficeMembershipLock officeLock,
      OfficeConsentRestriction consent,
      OfficeWriteRestriction writeRestriction,
      PlatformTransactionManager manager,
      @Value("${sairo.import.activation-undo-enabled:false}") boolean undoEnabled) {
    this.guard = guard;
    this.properties = properties;
    this.commands = commands;
    this.imported = imported;
    this.repository = repository;
    this.officeLock = officeLock;
    this.consent = consent;
    this.writeRestriction = writeRestriction;
    this.undoEnabled = undoEnabled;
    this.transactions = new TransactionTemplate(manager);
    this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  @Transactional(isolation = Isolation.REPEATABLE_READ)
  public Page list(StaffPrincipal principal, long batchId, PageQuery page) {
    long office = principal.officeId();
    guard.requirePermission(principal, batchId);
    ImportBatch batch = guard.find(office, batchId);
    if (batch.getTargetType() == ImportTargetType.PROPERTY && batch.getStatus().isEditable()) {
      return new Page(
          properties.defaultManager(principal),
          0,
          0,
          page.page(),
          page.size(),
          0,
          false,
          List.of());
    }
    requireFinished(batch, true);
    var counts = repository.counts(office, batchId);
    long total = counts.active() + counts.drafts();
    Long defaultManager = properties.defaultManager(principal);
    List<Row> rows =
        repository.list(office, principal.membershipId(), batchId, defaultManager != null, page);
    boolean undoBlocked =
        !undoEnabled
            || writeRestriction.businessDataWriteBlocked(office)
            || guard.managedBySupport(batchId);
    Set<Long> inUse =
        undoBlocked
            ? Set.of()
            : imported.referenced(
                office, rows.stream().filter(Row::undoable).map(Row::propertyId).toList());
    return new Page(
        defaultManager,
        counts.active(),
        counts.drafts(),
        page.page(),
        page.size(),
        total,
        ((long) page.page() + 1) * page.size() < total,
        rows.stream()
            .map(row -> undoBlocked || inUse.contains(row.propertyId()) ? row.notUndoable() : row)
            .toList());
  }

  @FunctionalInterface
  private interface Change {
    Activation apply(long propertyId, JsonNode row, boolean confirm);
  }

  public Result activate(StaffPrincipal principal, long batchId, JsonNode body) {
    validate(body, ACTIVATION_FIELDS);
    long office = principal.officeId();
    Set<String> selected = new HashSet<>();
    Set<Long> unresolved = repository.managerUnresolved(office, batchId, propertyIds(body));
    return change(
        principal,
        batchId,
        body,
        true,
        (id, row, confirm) -> {
          var result =
              commands.activateImported(
                  principal, id, row, confirm, !unresolved.contains(id), confirm ? null : selected);
          if ("ACTIVATED".equals(result.status())) {
            repository.recordActivation(
                office, batchId, id, result.version(), result.filled(), result.previousAddress());
          }
          return result;
        });
  }

  public Result undo(StaffPrincipal principal, long batchId, JsonNode body) {
    if (!undoEnabled) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    validate(body, UNDO_FIELDS);
    long office = principal.officeId();
    guard.requirePermission(principal, batchId);
    guard.find(office, batchId);
    return change(
        principal,
        batchId,
        body,
        false,
        (id, row, confirm) -> {
          properties.lockProperty(office, id);
          var filled = repository.findActivation(office, batchId, id);
          var result =
              imported.undoActivation(
                  principal,
                  id,
                  row.get("version").longValue(),
                  filled.map(Filled::version).orElse(null),
                  filled.map(Filled::untouched).orElse(false),
                  filled.map(Filled::fields).orElse(List.of()),
                  filled.map(Filled::previousAddress).orElse(null),
                  confirm);
          if ("RESTORED".equals(result.status())) {
            repository.clearActivation(office, batchId, id);
          }
          return result;
        });
  }

  private Result change(
      StaffPrincipal principal, long batchId, JsonNode body, boolean activating, Change change) {
    boolean confirm = body.get("confirm").booleanValue();
    List<Item> results = new ArrayList<>();
    for (JsonNode row : body.get("items")) {
      long id = row.get("propertyId").longValue();
      try {
        results.add(
            transactions.execute(
                tx -> {
                  long office = principal.officeId();
                  Optional<ImportBatch> batch = guard.lockIfPresent(office, batchId);
                  officeLock.lockShared(office);
                  guard.requirePermission(principal, batchId);
                  requireFinished(
                      batch.orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND)),
                      !activating);
                  guard.requireNotManagedBySupport(batchId);
                  if (writeRestriction.businessDataWriteBlocked(office)) {
                    throw new BusinessException(ErrorCode.OFFICE_WRITE_RESTRICTED);
                  }
                  if (activating) {
                    consent.requireWriteAllowed(office, CUSTOMER_DATA_SAVE);
                  }
                  if (!repository.contains(office, batchId, id)) {
                    return new Item(id, "RESOURCE_NOT_FOUND", null, null);
                  }
                  var result = change.apply(id, row, confirm);
                  return new Item(id, result.status(), result.version(), result.reason());
                }));
      } catch (BusinessException exception) {
        switch (exception.getErrorCode()) {
          case INVALID_REQUEST,
              RESOURCE_NOT_FOUND,
              VERSION_CONFLICT,
              PROPERTY_ARCHIVED,
              INCOMPLETE_FOR_ACTIVATION ->
              results.add(new Item(id, exception.getErrorCode().name(), null, null));
          default -> throw exception;
        }
      }
    }
    return new Result(confirm, List.copyOf(results));
  }

  private static void requireFinished(ImportBatch batch, boolean cancelledAllowed) {
    if (batch.getTargetType() != ImportTargetType.PROPERTY
        || (batch.getStatus() != ImportBatchStatus.COMPLETED
            && batch.getStatus() != ImportBatchStatus.FAILED
            && !(cancelledAllowed && batch.getStatus() == ImportBatchStatus.CANCELLED))) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private static void validate(JsonNode body, Set<String> fields) {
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
    for (JsonNode row : body.get("items")) {
      if (!row.isObject()
          || !fields.containsAll(row.propertyNames())
          || !positive(row.get("propertyId"))
          || !positive(row.get("version"))
          || (row.hasNonNull("managingMembershipId") && !positive(row.get("managingMembershipId")))
          || (row.hasNonNull("address") && !row.get("address").isString())
          || (row.hasNonNull("duplicateOverrideReason")
              && !row.get("duplicateOverrideReason").isString())
          || !ids.add(row.get("propertyId").longValue())) {
        throw new BusinessException(ErrorCode.INVALID_REQUEST);
      }
    }
  }

  private static List<Long> propertyIds(JsonNode body) {
    List<Long> ids = new ArrayList<>();
    body.get("items").forEach(row -> ids.add(row.get("propertyId").longValue()));
    return ids;
  }

  private static boolean positive(JsonNode node) {
    return node != null
        && node.isIntegralNumber()
        && node.canConvertToLong()
        && node.longValue() > 0;
  }
}
