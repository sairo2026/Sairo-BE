package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.response.ImportPreservationResponse;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.entity.ImportMappingItem;
import com.sairo.be.domain.migration.entity.ImportRowOutcome;
import com.sairo.be.domain.migration.repository.ImportRowCorrectionJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportRowResultRepository;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import com.sairo.be.global.security.StaffPrincipal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class ImportPreservationService {

  private final ImportGuard guard;
  private final ImportFileReader fileReader;
  private final ImportRowResultRepository rowResultRepository;
  private final ImportRowCorrectionJdbcRepository correctionRepository;
  private final Instant preservationCutover;

  public ImportPreservationService(
      ImportGuard guard,
      ImportFileReader fileReader,
      ImportRowResultRepository rowResultRepository,
      ImportRowCorrectionJdbcRepository correctionRepository,
      @Value("${app.import.preservation-cutover:2026-12-24T12:00:00Z}") String cutover) {
    this.preservationCutover = Instant.parse(cutover);
    this.guard = guard;
    this.fileReader = fileReader;
    this.rowResultRepository = rowResultRepository;
    this.correctionRepository = correctionRepository;
  }

  @Transactional(readOnly = true)
  public ImportPreservationResponse report(StaffPrincipal principal, Long batchId) {
    ImportBatch batch = guard.find(principal.officeId(), batchId);
    boolean executed =
        batch.getStatus() == ImportBatchStatus.COMPLETED
            || batch.getStatus() == ImportBatchStatus.FAILED
            || batch.getStatus() == ImportBatchStatus.EXECUTING
            || (batch.getStatus() == ImportBatchStatus.CANCELLED
                && !rowResultRepository.findRecordedRowNumbers(batchId).isEmpty());
    ImportLoadedData data =
        executed
            ? fileReader.loadWithLatestMapping(batch)
            : fileReader.loadForPreview(batch, fileReader.latestMapping(batch));
    data = data.withSensitiveColumnsExcluded();
    ParsedSheet sheet = data.sheet();
    BitSet succeeded = new BitSet();
    BitSet verified = new BitSet();
    long succeededCount = 0;
    long failedCount = 0;
    long skippedCount = 0;
    if (executed) {
      for (Integer number :
          rowResultRepository.findRowNumbersByResult(batchId, ImportRowOutcome.SUCCEEDED)) {
        succeeded.set(number);
      }
      boolean legacyBatch = batch.getCreatedAt().isBefore(preservationCutover);
      if (legacyBatch) {
        for (Integer number :
            rowResultRepository.findRowNumbersByResultSince(
                batchId, ImportRowOutcome.SUCCEEDED, preservationCutover)) {
          verified.set(number);
        }
      } else {
        verified.or(succeeded);
      }
      succeededCount = succeeded.cardinality();
      failedCount = rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.FAILED);
      skippedCount = rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.SKIPPED);
    }
    Map<Integer, Map<String, String>> corrections =
        executed ? correctionRepository.findByBatch(batchId) : Map.of();
    long total = sheet.rows().size();
    long unprocessed =
        executed ? Math.max(0, total - succeededCount - failedCount - skippedCount) : 0;
    List<ImportPreservationResponse.Column> columns = new ArrayList<>();
    boolean excludedHasData = false;
    boolean valuesLost = false;
    boolean legacy = executed && batch.getCreatedAt().isBefore(preservationCutover);
    for (int index = 0; index < sheet.headers().size(); index++) {
      String header = sheet.headers().get(index);
      ImportMappingItem item = find(data, header);
      String target = item == null ? null : item.getTargetField();
      String disposition;
      String excludedReason = null;
      String targetField = null;
      if (target == null) {
        disposition = executed ? "NOT_PRESERVED" : "EXCLUDED";
        excludedReason = executed ? null : ImportTargetFields.EXCLUDE_NOT_NEEDED;
      } else if (ImportTargetFields.isExtraInfo(target)) {
        disposition = "EXTRA_INFO";
      } else if (ImportTargetFields.isExcluded(target)) {
        disposition = "EXCLUDED";
        excludedReason = ImportTargetFields.excludedReason(target);
      } else {
        disposition = "MAPPED";
        targetField = target;
      }
      long nonEmpty = 0;
      long preserved = 0;
      for (ParsedRow row : sheet.rows()) {
        String value = row.cell(index);
        if (value == null || value.strip().isEmpty()) {
          continue;
        }
        nonEmpty++;
        if (ImportLoadedData.HIDDEN_VALUE.equals(value.strip())) {
          if (!"EXCLUDED".equals(disposition)) {
            valuesLost = true;
          }
          continue;
        }
        if ("EXCLUDED".equals(disposition)
            || "NOT_PRESERVED".equals(disposition)
            || !verified.get(row.rowNumber())) {
          continue;
        }
        Map<String, String> rowCorrections = corrections.getOrDefault(row.rowNumber(), Map.of());
        String effective = data.corrected(row, rowCorrections).cell(index);
        if (targetField != null
            && data.columnsOf(targetField).size() == 1
            && rowCorrections.containsKey(targetField)) {
          effective = rowCorrections.get(targetField);
        }
        if (effective != null && ImportLoadedData.HIDDEN_VALUE.equals(effective.strip())) {
          valuesLost = true;
        } else if (effective != null && !effective.strip().isEmpty()) {
          preserved++;
        } else {
          valuesLost = true;
        }
      }
      if ("NOT_PRESERVED".equals(disposition) && nonEmpty > 0) {
        valuesLost = true;
      }
      if ("EXCLUDED".equals(disposition) && nonEmpty > 0) {
        excludedHasData = true;
      }
      columns.add(
          new ImportPreservationResponse.Column(
              header,
              disposition,
              targetField,
              excludedReason,
              nonEmpty,
              executed ? preserved : null,
              executed ? nonEmpty - preserved : null));
    }
    return new ImportPreservationResponse(
        executed,
        completeness(
            executed,
            failedCount,
            unprocessed,
            excludedHasData,
            skippedCount,
            valuesLost,
            batch.getStatus() == ImportBatchStatus.CANCELLED,
            batch.getStatus() == ImportBatchStatus.EXECUTING,
            legacy),
        total,
        succeededCount,
        failedCount,
        skippedCount,
        unprocessed,
        columns);
  }

  private static String completeness(
      boolean executed,
      long failed,
      long unprocessed,
      boolean excludedHasData,
      long skipped,
      boolean valuesLost,
      boolean cancelled,
      boolean running,
      boolean legacy) {
    if (!executed) {
      return "NOT_EXECUTED";
    }
    if (running) {
      return "IN_PROGRESS";
    }
    if (cancelled) {
      return "CANCELLED";
    }
    if (failed > 0) {
      return "INCOMPLETE_FAILED_ROWS";
    }
    if (unprocessed > 0) {
      return "INCOMPLETE_UNPROCESSED";
    }
    if (valuesLost) {
      return "INCOMPLETE_VALUES_NOT_PRESERVED";
    }
    if (legacy) {
      return "INCOMPLETE_LEGACY_UNVERIFIED";
    }
    if (excludedHasData) {
      return "COMPLETE_WITH_EXCLUDED_COLUMNS";
    }
    if (skipped > 0) {
      return "COMPLETE_WITH_SKIPPED_DUPLICATES";
    }
    return "COMPLETE";
  }

  private static ImportMappingItem find(ImportLoadedData data, String header) {
    for (ImportMappingItem item : data.items()) {
      if (item.getSourceColumn().equals(header)) {
        return item;
      }
    }
    return null;
  }
}
