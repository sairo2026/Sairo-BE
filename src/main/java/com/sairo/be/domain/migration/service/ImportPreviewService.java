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
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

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
  private final int snapshotLimit;

  private final LinkedHashMap<SnapshotKey, SnapshotEntry> snapshots = new LinkedHashMap<>();
  private final Map<SnapshotKey, SnapshotEntry> inFlight = new HashMap<>();

  private final ImportGuard guard;
  private final ImportFileReader fileReader;
  private final ImportRowNormalizer normalizer;
  private final ImportDuplicateClassifier classifier;
  private final ImportBatchJdbcRepository jdbcRepository;
  private final CustomerImportService customerImportService;
  private final PropertyImportService propertyImportService;

  public ImportPreviewService(
      ImportGuard guard,
      ImportFileReader fileReader,
      ImportRowNormalizer normalizer,
      ImportDuplicateClassifier classifier,
      ImportBatchJdbcRepository jdbcRepository,
      CustomerImportService customerImportService,
      PropertyImportService propertyImportService,
      @Value("${sairo.migration.preview-slots:2}") int previewSlots,
      @Value("${sairo.migration.preview-snapshots:4}") int previewSnapshots) {
    if (previewSlots < 1 || previewSnapshots < previewSlots) {
      throw new IllegalArgumentException("preview-slots >= 1, preview-snapshots >= preview-slots");
    }
    this.computeSlots = new Semaphore(previewSlots, true);
    this.snapshotLimit = previewSnapshots;
    this.guard = guard;
    this.fileReader = fileReader;
    this.normalizer = normalizer;
    this.classifier = classifier;
    this.jdbcRepository = jdbcRepository;
    this.customerImportService = customerImportService;
    this.propertyImportService = propertyImportService;
  }

  private record SnapshotKey(
      long officeId, long batchId, String fileObjectKey, String sheetName, long mappingVersionId) {}

  private record Snapshot(ImportLoadedData data, List<Computed> resolved, Summary summary) {}

  @Name("agency.sairo.PreviewStages")
  @StackTrace(false)
  static final class PreviewStages extends Event {
    long batchId;
    String traceId;
    int rows;

    @Timespan(Timespan.NANOSECONDS)
    long slotWait;

    @Timespan(Timespan.NANOSECONDS)
    long fileLoad;

    @Timespan(Timespan.NANOSECONDS)
    long normalize;

    @Timespan(Timespan.NANOSECONDS)
    long lookups;

    @Timespan(Timespan.NANOSECONDS)
    long classify;

    @Timespan(Timespan.NANOSECONDS)
    long relations;

    @Timespan(Timespan.NANOSECONDS)
    long responseSummary;

    boolean complete;
    boolean reusedSnapshot;
  }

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
    if (!jdbcRepository.markPreviewed(
        principal.officeId(),
        batchId,
        batch.getVersion(),
        data.mapping().getId(),
        batch.getStatus() == ImportBatchStatus.MAPPING)) {
      throw new BusinessException(ErrorCode.VERSION_CONFLICT);
    }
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
    var reused = new PreviewStages();
    reused.batchId = batch.getId();
    reused.traceId = org.slf4j.MDC.get(com.sairo.be.global.error.TraceIds.MDC_KEY);
    reused.reusedSnapshot = true;
    reused.begin();
    try {
      Snapshot snapshot = entry.await(RESULT_WAIT_SECONDS);
      reused.rows = snapshot.resolved().size();
      reused.complete = true;
      return snapshot;
    } finally {
      reused.commit();
    }
  }

  private Snapshot compute(Long officeId, ImportBatch batch, ImportMappingVersion mapping) {
    var event = new PreviewStages();
    event.batchId = batch.getId();
    event.traceId = org.slf4j.MDC.get(com.sairo.be.global.error.TraceIds.MDC_KEY);
    event.begin();
    long started = System.nanoTime();
    boolean acquired = false;
    try {
      acquired = computeSlots.tryAcquire(COMPUTE_WAIT_SECONDS, TimeUnit.SECONDS);
      event.slotWait = System.nanoTime() - started;
      if (!acquired) {
        throw BusinessException.rateLimited(BUSY_RETRY_SECONDS);
      }
      long stage = System.nanoTime();
      ImportLoadedData data = fileReader.load(batch, mapping);
      event.fileLoad = System.nanoTime() - stage;
      List<Computed> resolved = resolveAll(officeId, batch, data, event);
      event.rows = resolved.size();
      stage = System.nanoTime();
      Summary summary = summaryOf(resolved);
      event.responseSummary = System.nanoTime() - stage;
      event.complete = true;
      return new Snapshot(data, resolved, summary);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw BusinessException.rateLimited(BUSY_RETRY_SECONDS);
    } finally {
      if (acquired) {
        computeSlots.release();
      }
      event.commit();
    }
  }

  private void forget(SnapshotKey key, SnapshotEntry entry) {
    synchronized (snapshots) {
      snapshots.remove(key, entry);
    }
  }

  public Summary summarize(Long officeId, ImportBatch batch, Long mappingVersionId) {
    ImportLoadedData data = fileReader.loadWithMapping(batch, mappingVersionId);
    return summaryOf(resolveAll(officeId, batch, data, new PreviewStages()));
  }

  private List<Computed> resolveAll(
      Long officeId, ImportBatch batch, ImportLoadedData data, PreviewStages event) {
    long stage = System.nanoTime();
    ImportTargetType type = batch.getTargetType();
    String sourceSystem = data.mapping().getSourceSystem();
    Map<String, String> columnByField = data.columnByField();
    List<NormalizedRow> normalizedRows = new ArrayList<>();
    for (ParsedRow row : data.sheet().rows()) {
      normalizedRows.add(
          normalizer.normalize(
              type,
              data.rawByField(row),
              columnByField,
              ImportTargetFields.autoSourceId(batch.getId(), row.rowNumber())));
    }
    event.normalize = System.nanoTime() - stage;
    stage = System.nanoTime();
    boolean scanOffice =
        type == ImportTargetType.CUSTOMER
            && normalizedRows.size() >= LOOKUP_CHUNK
            && normalizedRows.size() <= MAX_OFFICE_PREVIEW_ROWS
            && customerImportService.isSmallPreviewOffice(officeId);
    ImportDuplicateClassifier.Session session =
        scanOffice
            ? classifier.open(officeId, type, sourceSystem, normalizedRows, true)
            : classifier.open(officeId, type, sourceSystem, normalizedRows);
    event.lookups = System.nanoTime() - stage;
    stage = System.nanoTime();
    String sourceIdField = ImportTargetFields.sourceIdField(type);
    Set<String> seenIds = new HashSet<>();
    List<Computed> resolved = new ArrayList<>(normalizedRows.size());
    List<ParsedRow> rows = data.sheet().rows();
    for (int index = 0; index < rows.size(); index++) {
      NormalizedRow normalized = normalizedRows.get(index);
      List<RowWarning> warnings = new ArrayList<>(normalized.warnings());
      String id = normalized.sourceId();
      if (id != null && !seenIds.add(id)) {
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
    event.classify = System.nanoTime() - stage;
    stage = System.nanoTime();
    attachRelations(officeId, type, columnByField, resolved, scanOffice);
    event.relations = System.nanoTime() - stage;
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
    for (Computed item : resolved) {
      boolean error = item.warnings().stream().anyMatch(w -> w.severity() == Severity.ERROR);
      if (error) {
        errorRows++;
      }
      if (item.warnings().stream().anyMatch(w -> w.severity() == Severity.WARNING)) {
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
        existing);
  }

  private PreviewRow toRow(ImportLoadedData data, Computed item) {
    Map<String, Object> values = new LinkedHashMap<>();
    item.normalized()
        .values()
        .forEach((field, value) -> values.put(field, value == null ? null : jsonValue(value)));
    return new PreviewRow(
        item.row().rowNumber(),
        data.sourceValues(item.row()),
        values,
        item.normalized().unitConversions().stream()
            .map(
                conversion ->
                    new UnitConversion(
                        conversion.field(),
                        conversion.sourceValue(),
                        jsonValue(conversion.targetValue()),
                        conversion.ruleCode()))
            .toList(),
        item.matches(),
        item.warnings().stream()
            .map(w -> new Warning(w.code(), w.field(), w.message(), w.severity().name()))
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

  private void attachRelations(
      Long officeId,
      ImportTargetType type,
      Map<String, String> columnByField,
      List<Computed> computed,
      boolean scanOffice) {
    if (type == ImportTargetType.CUSTOMER) {
      attachCustomerRelations(officeId, columnByField, computed, scanOffice);
    } else if (type == ImportTargetType.PROPERTY) {
      attachPropertyRelations(officeId, columnByField, computed);
    }
  }

  private void attachCustomerRelations(
      Long officeId,
      Map<String, String> columnByField,
      List<Computed> computed,
      boolean scanOffice) {
    Set<String> names = new LinkedHashSet<>();
    for (Computed item : computed) {
      String name = compact(item.normalized().values().get(ImportTargetFields.CUSTOMER_NAME));
      if (!name.isEmpty()) {
        names.add(name);
      }
    }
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
    String column = columnByField.get(ImportTargetFields.CUSTOMER_NAME);
    for (Computed item : computed) {
      String name = compact(item.normalized().values().get(ImportTargetFields.CUSTOMER_NAME));
      String phone = digits(item.normalized().values().get(ImportTargetFields.CUSTOMER_PHONE));
      for (CustomerImportService.MatchCandidate candidate : byName.getOrDefault(name, List.of())) {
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
    for (Computed item : computed) {
      String address = compact(item.normalized().values().get(ImportTargetFields.PROPERTY_ADDRESS));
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
    for (Computed item : computed) {
      String address = compact(item.normalized().values().get(ImportTargetFields.PROPERTY_ADDRESS));
      String detail =
          compact(item.normalized().values().get(ImportTargetFields.PROPERTY_ADDRESS_DETAIL));
      for (PropertyImportService.MatchCandidate candidate :
          byAddress.getOrDefault(address, List.of())) {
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

  private static String compact(Object value) {
    return value == null ? "" : value.toString().replaceAll("\\s+", "").toLowerCase();
  }

  private static String digits(Object value) {
    return value == null ? "" : value.toString().replaceAll("\\D", "");
  }
}
