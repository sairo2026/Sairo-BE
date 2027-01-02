package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.customer.service.CustomerImportService;
import com.sairo.be.domain.migration.dto.response.ImportPreviewResponse;
import com.sairo.be.domain.migration.dto.response.ImportPreviewResponse.DuplicateWarning;
import com.sairo.be.domain.migration.dto.response.ImportPreviewResponse.PreviewRow;
import com.sairo.be.domain.migration.dto.response.ImportPreviewResponse.RelationMatch;
import com.sairo.be.domain.migration.dto.response.ImportPreviewResponse.Summary;
import com.sairo.be.domain.migration.dto.response.ImportPreviewResponse.UnitConversion;
import com.sairo.be.domain.migration.dto.response.ImportPreviewResponse.Warning;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.entity.ImportMappingVersion;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository;
import com.sairo.be.domain.migration.service.NormalizedRow.RowWarning;
import com.sairo.be.domain.migration.service.NormalizedRow.Severity;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.property.service.PropertyImportService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.PageQuery;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Service
public class ImportPreviewService {

  private static final int LOOKUP_CHUNK = 500;
  private static final int MAX_OFFICE_PREVIEW_ROWS = 10_000;
  private static final int CUSTOMER_RELATION_LOOKUP_CHUNK = 2_000;
  private static final int MAX_MATCHES_PER_ROW = 3;
  private static final long SNAPSHOT_TTL_NANOS = TimeUnit.SECONDS.toNanos(60);
  private static final long COMPUTE_WAIT_SECONDS = 15;
  private static final long RESULT_WAIT_SECONDS = 25;
  private static final long BUSY_RETRY_SECONDS = 10;

  private final Semaphore computeSlots;
  private final CustomerPreviewReads customerReads = new CustomerPreviewReads();
  private final int snapshotLimit;

  private final LinkedHashMap<SnapshotKey, SnapshotEntry> snapshots = new LinkedHashMap<>();
  private final Map<SnapshotKey, SnapshotEntry> inFlight = new HashMap<>();

  private final ImportGuard guard;
  private final TransactionTemplate transaction;
  private final ImportFileReader fileReader;
  private final ImportRowNormalizer normalizer;
  private final ImportDuplicateClassifier classifier;
  private final ImportBatchJdbcRepository jdbcRepository;
  private final CustomerImportService customerImportService;
  private final PropertyImportService propertyImportService;
  private final ContractImportLinker contractLinker;

  public ImportPreviewService(
      ImportGuard guard,
      PlatformTransactionManager transactionManager,
      ImportFileReader fileReader,
      ImportRowNormalizer normalizer,
      ImportDuplicateClassifier classifier,
      ImportBatchJdbcRepository jdbcRepository,
      CustomerImportService customerImportService,
      PropertyImportService propertyImportService,
      ContractImportLinker contractLinker,
      @Value("${sairo.migration.preview-slots:2}") int previewSlots,
      @Value("${sairo.migration.preview-snapshots:4}") int previewSnapshots) {
    if (previewSlots < 1 || previewSnapshots < previewSlots) {
      throw new IllegalArgumentException("preview-slots >= 1, preview-snapshots >= preview-slots");
    }
    this.computeSlots = new Semaphore(previewSlots, true);
    this.snapshotLimit = previewSnapshots;
    this.guard = guard;
    this.transaction = new TransactionTemplate(transactionManager);
    this.fileReader = fileReader;
    this.normalizer = normalizer;
    this.classifier = classifier;
    this.jdbcRepository = jdbcRepository;
    this.customerImportService = customerImportService;
    this.propertyImportService = propertyImportService;
    this.contractLinker = contractLinker;
  }

  private record SnapshotKey(
      long officeId, long batchId, String fileObjectKey, String sheetName, long mappingVersionId) {}

  private record Snapshot(ImportLoadedData data, List<Computed> resolved, Summary summary) {}

  private static final class SnapshotEntry {

    private final CompletableFuture<Snapshot> result = new CompletableFuture<>();
    private volatile long completedAt;

    void complete(Snapshot snapshot) {
      completedAt = System.nanoTime();
      result.complete(snapshot);
    }

    void fail(Throwable failure) {
      result.completeExceptionally(failure);
    }

    boolean expired(long now) {
      return result.isDone()
          && (result.isCompletedExceptionally() || now - completedAt > SNAPSHOT_TTL_NANOS);
    }

    Snapshot await(long seconds) {
      try {
        return result.get(seconds, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw BusinessException.rateLimited(BUSY_RETRY_SECONDS);
      } catch (TimeoutException e) {
        throw BusinessException.rateLimited(BUSY_RETRY_SECONDS);
      } catch (ExecutionException e) {
        if (e.getCause() instanceof RuntimeException runtime) {
          throw runtime;
        }
        if (e.getCause() instanceof Error error) {
          throw error;
        }
        throw new IllegalStateException(e.getCause());
      }
    }
  }

  private record Computed(
      ParsedRow row,
      NormalizedRow normalized,
      List<RowWarning> warnings,
      ImportDuplicateClassifier.Judgement judgement,
      List<RelationMatch> matches) {

    Long existingTargetId() {
      return judgement.matchedEntityId();
    }
  }

  public ImportPreviewResponse preview(
      StaffPrincipal principal, Long batchId, Integer page, Integer size) {
    PageQuery pageQuery = PageQuery.of(page, size);
    ImportBatch batch = guard.find(principal.officeId(), batchId);
    guard.requireEditable(batch);
    if (batch.getStatus() == ImportBatchStatus.UPLOADED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Snapshot snapshot = snapshot(principal.officeId(), batch);
    ImportLoadedData data = snapshot.data();
    ImportTargetType type = batch.getTargetType();
    String sourceSystem = data.mapping().getSourceSystem();
    List<Computed> resolved = snapshot.resolved();
    Summary summary = snapshot.summary();

    long offset = (long) pageQuery.page() * pageQuery.size();
    int from = (int) Math.min(offset, resolved.size());
    int to = from + Math.min(pageQuery.size(), resolved.size() - from);
    List<PreviewRow> rows = new ArrayList<>();
    List<DuplicateWarning> duplicates = new ArrayList<>();
    String sourceType = type.name();
    for (Computed item : resolved.subList(from, to)) {
      rows.add(toRow(data, item));
      if (item.existingTargetId() != null) {
        duplicates.add(
            new DuplicateWarning(
                item.row().rowNumber(),
                sourceSystem,
                sourceType,
                item.normalized().displaySourceId(),
                item.existingTargetId(),
                item.judgement().reason().name(),
                item.judgement().matchedArchived()));
      }
    }
    // 공유 계산이 끝난 뒤 요청자마다 다시 확인한다. 파일 읽기와 계산 대기 중에는 잠그지 않는다.
    transaction.executeWithoutResult(
        status -> {
          guard.lock(principal.officeId(), batchId);
          guard.requirePermission(principal, batchId);
          if (!jdbcRepository.markPreviewed(
              principal.officeId(),
              batchId,
              batch.getVersion(),
              data.mapping().getId(),
              batch.getStatus() == ImportBatchStatus.MAPPING)) {
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
          }
        });
    return new ImportPreviewResponse(
        rows, duplicates, summary, pageQuery.page(), pageQuery.size(), resolved.size());
  }

  private Snapshot snapshot(Long officeId, ImportBatch batch) {
    ImportMappingVersion mapping = fileReader.latestMapping(batch);
    SnapshotKey key =
        new SnapshotKey(
            officeId,
            batch.getId(),
            batch.getFileObjectKey(),
            batch.getSelectedSheetName(),
            mapping.getId());
    SnapshotEntry entry;
    boolean computing = false;
    synchronized (snapshots) {
      entry = snapshots.get(key);
      if (entry != null && entry.expired(System.nanoTime())) {
        snapshots.remove(key);
        entry = null;
      }
      if (entry == null) {
        entry = inFlight.get(key);
        if (entry == null) {
          entry = new SnapshotEntry();
          inFlight.put(key, entry);
          computing = true;
        }
      }
    }
    if (computing) {
      try {
        Snapshot snapshot = compute(officeId, batch, mapping);
        synchronized (snapshots) {
          entry.complete(snapshot);
          inFlight.remove(key);
          snapshots.put(key, entry);
          while (snapshots.size() > snapshotLimit) {
            snapshots.remove(snapshots.keySet().iterator().next());
          }
        }
        WeakReference<SnapshotEntry> computed = new WeakReference<>(entry);
        CompletableFuture.runAsync(
            () -> {
              SnapshotEntry stale = computed.get();
              if (stale != null) {
                forget(key, stale);
              }
            },
            CompletableFuture.delayedExecutor(SNAPSHOT_TTL_NANOS, TimeUnit.NANOSECONDS));
        return snapshot;
      } catch (RuntimeException | Error e) {
        synchronized (snapshots) {
          inFlight.remove(key, entry);
          snapshots.remove(key, entry);
          entry.fail(e);
        }
        throw e;
      }
    }
    return entry.await(RESULT_WAIT_SECONDS);
  }

  private Snapshot compute(Long officeId, ImportBatch batch, ImportMappingVersion mapping) {
    boolean acquired;
    try {
      acquired = computeSlots.tryAcquire(COMPUTE_WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw BusinessException.rateLimited(BUSY_RETRY_SECONDS);
    }
    if (!acquired) {
      throw BusinessException.rateLimited(BUSY_RETRY_SECONDS);
    }
    try {
      ImportLoadedData data = fileReader.loadForPreview(batch, mapping);
      data.requireNoSensitiveMapping();
      List<Computed> resolved = resolveAll(officeId, batch, data, true);
      return new Snapshot(data, resolved, summaryOf(resolved));
    } finally {
      computeSlots.release();
    }
  }

  private void forget(SnapshotKey key, SnapshotEntry entry) {
    synchronized (snapshots) {
      snapshots.remove(key, entry);
    }
  }

  public Summary summarize(Long officeId, ImportBatch batch, Long mappingVersionId) {
    ImportMappingVersion mapping = fileReader.mappingOf(batch, mappingVersionId);
    ImportLoadedData data = fileReader.loadForPreview(batch, mapping);
    data.requireNoSensitiveMapping();
    return summaryOf(resolveAll(officeId, batch, data, false));
  }

  private List<Computed> resolveAll(
      Long officeId, ImportBatch batch, ImportLoadedData data, boolean preview) {
    ImportTargetType type = batch.getTargetType();
    String sourceSystem = data.mapping().getSourceSystem();
    Map<String, String> columnByField = data.columnByFieldMarked();
    var fields = data.previewFields();
    var headers = new ImportSensitiveColumns.PreviewHeaders();
    boolean hasExtras = !data.extraColumns().isEmpty();
    List<NormalizedRow> parsed = new ArrayList<>(data.sheet().rows().size());
    for (ParsedRow row : data.sheet().rows()) {
      parsed.add(
          normalizer.normalize(
              type,
              fields.apply(row),
              columnByField,
              ImportTargetFields.autoSourceId(batch.getId(), row.rowNumber()),
              hasExtras ? data.extras(row) : List.of(),
              headers));
    }
    List<NormalizedRow> normalizedRows = contractLinker.link(officeId, data, parsed);
    boolean scanOffice =
        type == ImportTargetType.CUSTOMER
            && normalizedRows.size() >= LOOKUP_CHUNK
            && normalizedRows.size() <= MAX_OFFICE_PREVIEW_ROWS
            && customerImportService.isSmallPreviewOffice(officeId);
    List<String> names =
        type == ImportTargetType.CUSTOMER
            ? normalizedRows.stream()
                .map(
                    item ->
                        ImportMatchKeys.compact(
                            item.values().get(ImportTargetFields.CUSTOMER_NAME)))
                .toList()
            : List.of();
    var lookups =
        customerReads.read(
            preview && !scanOffice && names.size() >= CUSTOMER_RELATION_LOOKUP_CHUNK,
            () ->
                scanOffice
                    ? classifier.open(officeId, type, sourceSystem, normalizedRows, true)
                    : classifier.open(officeId, type, sourceSystem, normalizedRows),
            () -> customerCandidates(officeId, names, scanOffice));
    ImportDuplicateClassifier.Session session = lookups.classification();
    String sourceIdField = ImportTargetFields.sourceIdField(type);
    Set<String> seenIds = new HashSet<>();
    List<Computed> resolved = new ArrayList<>(normalizedRows.size());
    List<ParsedRow> rows = data.sheet().rows();
    for (int index = 0; index < rows.size(); index++) {
      NormalizedRow normalized = normalizedRows.get(index);
      List<RowWarning> warnings = normalized.warnings();
      String id = normalized.sourceId();
      if (id != null && !seenIds.add(id)) {
        warnings = new ArrayList<>(warnings);
        warnings.add(
            new RowWarning(
                "DUPLICATE_SOURCE_ID_IN_FILE",
                sourceIdField,
                "같은 원본 ID가 앞선 줄에 있어 앞선 줄과 같은 레코드로 연결합니다.",
                Severity.WARNING));
      }
      ImportDuplicateClassifier.Judgement judgement = session.judge(normalized);
      if (!judgement.skipped() && !normalized.hasError()) {
        session.markCreated(normalized);
      }
      resolved.add(
          new Computed(rows.get(index), normalized, warnings, judgement, new ArrayList<>()));
    }
    if (type == ImportTargetType.CUSTOMER) {
      attachCustomerRelations(columnByField, resolved, names, lookups.candidates());
    } else if (type == ImportTargetType.PROPERTY) {
      attachPropertyRelations(officeId, columnByField, resolved);
    } else {
      attachContractRelations(columnByField, resolved);
    }
    return resolved;
  }

  private static Summary summaryOf(List<Computed> resolved) {
    int errorRows = 0;
    int warningRows = 0;
    int newRows = 0;
    int alreadyImported = 0;
    int inFile = 0;
    int existing = 0;
    int relationRows = 0;
    boolean recoveryManagerRequired = false;
    int managerUnresolved = 0;
    int dealNotSaved = 0;
    int customerLinkRequired = 0;
    int customerNameOnly = 0;
    for (Computed item : resolved) {
      boolean error = false;
      boolean warning = false;
      boolean needsManager = false;
      for (RowWarning issue : item.warnings()) {
        error |= issue.severity() == Severity.ERROR;
        warning |= issue.severity() == Severity.WARNING;
        needsManager |= PropertyManagerLinker.RECOVERY_MANAGER_REQUIRED.equals(issue.code());
      }
      if (error) {
        errorRows++;
      }
      if (warning) {
        warningRows++;
      }
      if (item.judgement().skipped()) {
        switch (item.judgement().reason()) {
          case ALREADY_IMPORTED -> alreadyImported++;
          case DUPLICATE_IN_FILE -> inFile++;
          case DUPLICATE_EXISTING -> existing++;
        }
      } else if (!error) {
        newRows++;
        recoveryManagerRequired |= needsManager;
        if (item.normalized().managerIssue() != null) {
          managerUnresolved++;
        }
        if (item.normalized().dealIssue() != null) {
          dealNotSaved++;
        }
        String customer = item.normalized().customerIssue();
        if (ContractImportLinker.CUSTOMER_LINK_REQUIRED.equals(customer)) {
          customerLinkRequired++;
        } else if (customer != null) {
          customerNameOnly++;
        }
      }
      if (!item.matches().isEmpty()) {
        relationRows++;
      }
    }
    return new Summary(
        resolved.size(),
        errorRows,
        warningRows,
        alreadyImported + inFile + existing,
        relationRows,
        newRows,
        alreadyImported,
        inFile,
        existing,
        recoveryManagerRequired,
        managerUnresolved,
        dealNotSaved,
        customerLinkRequired,
        customerNameOnly);
  }

  private PreviewRow toRow(ImportLoadedData data, Computed item) {
    Map<String, Object> values = new LinkedHashMap<>();
    item.normalized()
        .values()
        .forEach(
            (field, value) ->
                values.put(
                    field,
                    value == null
                        ? null
                        : value instanceof String text
                                && ImportLoadedData.HIDDEN_VALUE.equals(
                                    ImportLoadedData.shown(
                                        data.columnByFieldMarked().get(field), field, text))
                            ? ImportLoadedData.HIDDEN_VALUE
                            : jsonValue(value)));
    return new PreviewRow(
        item.row().rowNumber(),
        data.sourceValues(item.row()),
        values,
        item.normalized().unitConversions().stream()
            .map(
                conversion ->
                    new UnitConversion(
                        conversion.field(),
                        ImportLoadedData.shown(
                            data.columnByFieldMarked().get(conversion.field()),
                            conversion.field(),
                            conversion.sourceValue()),
                        jsonValue(conversion.targetValue()),
                        conversion.ruleCode()))
            .toList(),
        item.matches(),
        item.warnings().stream()
            .map(
                w ->
                    new Warning(
                        w.code(),
                        w.field(),
                        w.message(),
                        w.severity().name(),
                        ImportRowResultService.suggestion(
                            w.field(), w.field() == null ? null : values.get(w.field()))))
            .toList(),
        item.judgement().skipped() ? item.judgement().reason().name() : "NEW",
        item.judgement().matchedEntityId());
  }

  private static Object jsonValue(Object value) {
    if (value instanceof Number || value instanceof Boolean) {
      return value;
    }
    return value.toString();
  }

  private static void attachContractRelations(
      Map<String, String> columnByField, List<Computed> computed) {
    for (Computed item : computed) {
      ContractImportLink link = item.normalized().contract();
      if (link == null) {
        continue;
      }
      attachLink(
          item,
          columnByField.getOrDefault(
              ImportTargetFields.CONTRACT_PROPERTY_SOURCE_ID,
              columnByField.get(ImportTargetFields.CONTRACT_PROPERTY_ADDRESS)),
          ImportTargetType.PROPERTY,
          link.propertyId());
      attachLink(
          item,
          columnByField.get(ImportTargetFields.CONTRACT_SELLER_NAME),
          ImportTargetType.CUSTOMER,
          link.sellerCustomerId());
      attachLink(
          item,
          columnByField.get(ImportTargetFields.CONTRACT_BUYER_NAME),
          ImportTargetType.CUSTOMER,
          link.buyerCustomerId());
    }
  }

  private static void attachLink(
      Computed item, String column, ImportTargetType type, Long targetId) {
    if (targetId != null) {
      item.matches().add(new RelationMatch(column, type.name(), targetId, 1.0));
    }
  }

  private Map<String, List<CustomerImportService.MatchCandidate>> customerCandidates(
      Long officeId, List<String> keys, boolean scanOffice) {
    if (keys.isEmpty()) {
      return Map.of();
    }
    Set<String> names = new LinkedHashSet<>(keys);
    names.remove("");
    Map<String, List<CustomerImportService.MatchCandidate>> byName = new HashMap<>();
    List<String> nameList = new ArrayList<>(names);
    int chunkSize = scanOffice ? nameList.size() : CUSTOMER_RELATION_LOOKUP_CHUNK;
    for (int start = 0; start < nameList.size(); start += chunkSize) {
      List<String> chunk = nameList.subList(start, Math.min(start + chunkSize, nameList.size()));
      List<CustomerImportService.MatchCandidate> candidates =
          scanOffice
              ? customerImportService.findMatchCandidates(
                  officeId, chunk, MAX_MATCHES_PER_ROW + 1, true)
              : customerImportService.findMatchCandidates(officeId, chunk, MAX_MATCHES_PER_ROW + 1);
      for (CustomerImportService.MatchCandidate candidate : candidates) {
        byName.computeIfAbsent(candidate.normalizedName(), key -> new ArrayList<>()).add(candidate);
      }
    }
    return byName;
  }

  private static void attachCustomerRelations(
      Map<String, String> columnByField,
      List<Computed> computed,
      List<String> keys,
      Map<String, List<CustomerImportService.MatchCandidate>> byName) {
    String column = columnByField.get(ImportTargetFields.CUSTOMER_NAME);
    for (int i = 0; i < computed.size(); i++) {
      var candidates = byName.get(keys.get(i));
      if (candidates == null) {
        continue;
      }
      Computed item = computed.get(i);
      String phone =
          ImportMatchKeys.digits(item.normalized().values().get(ImportTargetFields.CUSTOMER_PHONE));
      for (CustomerImportService.MatchCandidate candidate : candidates) {
        if (item.matches().size() >= MAX_MATCHES_PER_ROW
            || (item.existingTargetId() != null
                && item.existingTargetId() == candidate.customerId())) {
          continue;
        }
        double confidence;
        if (!phone.isEmpty()
            && (phone.equals(candidate.phoneDigits())
                || phone.equals(candidate.secondaryPhoneDigits()))) {
          confidence = 0.9;
        } else if (phone.isEmpty()) {
          confidence = 0.5;
        } else {
          confidence = 0.4;
        }
        item.matches()
            .add(
                new RelationMatch(
                    column, ImportTargetType.CUSTOMER.name(), candidate.customerId(), confidence));
      }
    }
  }

  private void attachPropertyRelations(
      Long officeId, Map<String, String> columnByField, List<Computed> computed) {
    Set<String> addresses = new LinkedHashSet<>();
    String[] keys = new String[computed.size()];
    for (int i = 0; i < computed.size(); i++) {
      Computed item = computed.get(i);
      String address =
          ImportMatchKeys.compact(
              item.normalized().values().get(ImportTargetFields.PROPERTY_ADDRESS));
      keys[i] = address;
      if (!address.isEmpty()) {
        addresses.add(address);
      }
    }
    Map<String, List<PropertyImportService.MatchCandidate>> byAddress = new HashMap<>();
    List<String> addressList = new ArrayList<>(addresses);
    for (int start = 0; start < addressList.size(); start += LOOKUP_CHUNK) {
      for (PropertyImportService.MatchCandidate candidate :
          propertyImportService.findMatchCandidates(
              officeId,
              addressList.subList(start, Math.min(start + LOOKUP_CHUNK, addressList.size())),
              MAX_MATCHES_PER_ROW + 1)) {
        byAddress
            .computeIfAbsent(candidate.normalizedAddress(), key -> new ArrayList<>())
            .add(candidate);
      }
    }
    String column = columnByField.get(ImportTargetFields.PROPERTY_ADDRESS);
    for (int i = 0; i < computed.size(); i++) {
      var candidates = byAddress.get(keys[i]);
      if (candidates == null) {
        continue;
      }
      Computed item = computed.get(i);
      String detail =
          ImportMatchKeys.compact(
              item.normalized().values().get(ImportTargetFields.PROPERTY_ADDRESS_DETAIL));
      for (PropertyImportService.MatchCandidate candidate : candidates) {
        if (item.matches().size() >= MAX_MATCHES_PER_ROW
            || (item.existingTargetId() != null
                && item.existingTargetId() == candidate.propertyId())) {
          continue;
        }
        double confidence;
        if (detail.equals(candidate.normalizedAddressDetail())) {
          confidence = detail.isEmpty() ? 0.8 : 0.9;
        } else {
          confidence = 0.4;
        }
        item.matches()
            .add(
                new RelationMatch(
                    column, ImportTargetType.PROPERTY.name(), candidate.propertyId(), confidence));
      }
    }
  }
}
