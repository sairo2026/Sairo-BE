package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.entity.ImportRowOutcome;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportBatchRepository;
import com.sairo.be.domain.migration.repository.ImportRowCorrectionJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportRowResultRepository;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.LogMasking;
import com.sairo.be.global.support.OfficeMembershipLock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class ImportRunService {

  private static final int REASON_MAX = 1_000;
  private static final int MATCH_ATTEMPTS = 3;

  private final ImportBatchRepository batchRepository;
  private final ImportRowResultRepository rowResultRepository;
  private final ImportFileReader fileReader;
  private final ImportRowNormalizer normalizer;
  private final ImportRunTransactions transactions;
  private final ImportDuplicateClassifier classifier;
  private final ImportRowCorrectionJdbcRepository correctionRepository;
  private final OfficeMembershipLock officeLock;
  private final TransactionTemplate transaction;
  private final ContractImportLinker contractLinker;

  public ImportRunService(
      ImportBatchRepository batchRepository,
      ImportRowResultRepository rowResultRepository,
      ImportFileReader fileReader,
      ImportRowNormalizer normalizer,
      ImportRunTransactions transactions,
      ImportDuplicateClassifier classifier,
      ImportRowCorrectionJdbcRepository correctionRepository,
      OfficeMembershipLock officeLock,
      PlatformTransactionManager transactionManager,
      ContractImportLinker contractLinker) {
    this.batchRepository = batchRepository;
    this.rowResultRepository = rowResultRepository;
    this.fileReader = fileReader;
    this.normalizer = normalizer;
    this.transactions = transactions;
    this.classifier = classifier;
    this.correctionRepository = correctionRepository;
    this.officeLock = officeLock;
    this.transaction = new TransactionTemplate(transactionManager);
    this.contractLinker = contractLinker;
  }

  private ImportLoadedData loadData(ImportBatch batch, Long mappingVersionId) {
    return mappingVersionId == null
        ? fileReader.loadWithLatestMapping(batch)
        : fileReader.loadWithMapping(batch, mappingVersionId);
  }

  public void run(long batchId, StaffPrincipal principal, boolean retryOnly) {
    run(batchId, principal, retryOnly, null);
  }

  public void run(
      long batchId, StaffPrincipal principal, boolean retryOnly, Long mappingVersionId) {
    run(batchId, principal, retryOnly, mappingVersionId, null);
  }

  public void run(
      long batchId,
      StaffPrincipal principal,
      boolean retryOnly,
      Long mappingVersionId,
      Instant queuedGeneration) {
    run(batchId, principal, retryOnly, mappingVersionId, queuedGeneration, null);
  }

  public void run(
      long batchId,
      StaffPrincipal principal,
      boolean retryOnly,
      Long mappingVersionId,
      Instant queuedGeneration,
      Long managingMembershipId) {
    Instant generation = queuedGeneration;
    try {
      ImportBatch batch = batchRepository.findById(batchId).orElseThrow();
      if (generation == null) {
        generation = batch.getUpdatedAt();
      }
      transactions.requireWritable(principal, batch);
      Set<Integer> recorded = new HashSet<>(rowResultRepository.findRecordedRowNumbers(batchId));
      ImportLoadedData data = loadData(batch, mappingVersionId);
      if (completeMapping(principal, data, generation)) {
        data = loadData(batch, mappingVersionId);
      }
      data = data.withSensitiveColumnsExcluded();
      Set<Integer> skip =
          retryOnly ? new HashSet<>(rowResultRepository.findFinishedRowNumbers(batchId)) : Set.of();
      String sourceSystem = data.mapping().getSourceSystem();
      List<ParsedRow> rows = data.sheet().rows();
      List<NormalizedRow> normalizedRows = new ArrayList<>(rows.size());
      Map<Integer, Map<String, String>> corrections = correctionRepository.findByBatch(batchId);
      Map<String, String> columnByField = data.columnByFieldMarked();
      for (ParsedRow row : rows) {
        Map<String, String> rowCorrections = corrections.getOrDefault(row.rowNumber(), Map.of());
        Map<String, String> raw = data.rawByField(row, rowCorrections);
        normalizedRows.add(
            normalizer.normalize(
                batch.getTargetType(),
                raw,
                columnByField,
                ImportTargetFields.autoSourceId(batch.getId(), row.rowNumber()),
                data.extras(row, rowCorrections)));
      }
      normalizedRows = contractLinker.link(batch.getOfficeId(), data, normalizedRows);
      ImportDuplicateClassifier.Session session =
          classifier.open(batch.getOfficeId(), batch.getTargetType(), sourceSystem, normalizedRows);
      boolean freshCustomers =
          batch.getTargetType() == ImportTargetType.CUSTOMER
              && !retryOnly
              && recorded.isEmpty()
              && managingMembershipId == null;
      int nextGroup = 0;
      for (int index = 0; index < rows.size(); index++) {
        int end = index + ImportRunTransactions.CUSTOMER_GROUP_SIZE;
        if (freshCustomers && index >= nextGroup && end <= rows.size()) {
          nextGroup = end;
          if (tryCustomers(
              principal,
              batch,
              sourceSystem,
              rows.subList(index, end),
              normalizedRows.subList(index, end),
              session,
              generation)) {
            index = end - 1;
            continue;
          }
        }
        ParsedRow row = rows.get(index);
        if (skip.contains(row.rowNumber())) {
          continue;
        }
        processRow(
            principal,
            batch,
            sourceSystem,
            row,
            normalizedRows.get(index),
            session,
            recorded.contains(row.rowNumber()),
            managingMembershipId,
            generation);
      }
      transactions.finish(batchId, generation);
    } catch (ImportRunTransactions.StaleExecutionException e) {
      log.warn("데이터 이전 작업이 복구되었거나 다시 시작되어 중단합니다. batchId={}", batchId);
    } catch (RuntimeException e) {
      log.error(
          "데이터 이전 실행이 중단됐습니다. batchId={} failureType={} sqlState={}",
          batchId,
          e.getClass().getSimpleName(),
          LogMasking.sqlState(e));
      transactions.markFailed(batchId, generation, stopReason(e));
    }
  }

  private boolean completeMapping(
      StaffPrincipal principal, ImportLoadedData data, Instant generation) {
    long batchId = data.batch().getId();
    return Boolean.TRUE.equals(
        transaction.execute(
            status -> {
              ImportBatch current = batchRepository.findForUpdateById(batchId).orElseThrow();
              if (current.getStatus() != ImportBatchStatus.EXECUTING
                  || generation == null
                  || !generation.equals(current.getUpdatedAt())) {
                throw new ImportRunTransactions.StaleExecutionException();
              }
              officeLock.lockShared(current.getOfficeId());
              transactions.requireWritable(principal, current);
              boolean changed = fileReader.completeMappingItems(data);
              if (changed) {
                transactions.requireWritable(principal, current);
              }
              return changed;
            }));
  }

  private boolean tryCustomers(
      StaffPrincipal principal,
      ImportBatch batch,
      String sourceSystem,
      List<ParsedRow> rows,
      List<NormalizedRow> normalized,
      ImportDuplicateClassifier.Session session,
      Instant generation) {
    if (!session.allNewCustomers(normalized)) return false;
    List<ImportRunTransactions.CustomerRow> group = new ArrayList<>(rows.size());
    for (int i = 0; i < rows.size(); i++) {
      group.add(new ImportRunTransactions.CustomerRow(rows.get(i).rowNumber(), normalized.get(i)));
    }
    try {
      if (!transactions.writeNewCustomers(principal, batch, sourceSystem, group, generation))
        return false;
    } catch (BusinessException e) {
      if (stopsRun(e)) throw e;
      return false;
    } catch (ImportRowRejectedException
        | DataIntegrityViolationException
        | ImportRunTransactions.MatchChangedException e) {
      // 묶음이 롤백된 뒤 줄별로 다시 판정한다. 커밋 여부를 모르는 장애는 재시도하지 않는다.
      return false;
    } catch (ImportRunTransactions.StaleExecutionException e) {
      throw e;
    } catch (RuntimeException e) {
      requireAlreadyFinished(
          batch,
          group.stream().map(ImportRunTransactions.CustomerRow::number).toList(),
          generation,
          e);
    }
    // 트랜잭션이 커밋되기 전에는 중복 판정에 반영하지 않는다.
    normalized.forEach(session::markCreated);
    return true;
  }

  private boolean recordSkipped(
      StaffPrincipal principal,
      ImportBatch batch,
      String sourceSystem,
      int rowNumber,
      NormalizedRow normalized,
      ImportDuplicateClassifier.Judgement judgement,
      boolean resultRecorded,
      Instant generation) {
    try {
      return transactions.recordSkipped(
          principal,
          batch,
          sourceSystem,
          normalized,
          rowNumber,
          judgement.reason(),
          judgement.matchedEntityId(),
          resultRecorded,
          generation);
    } catch (ImportRunTransactions.StaleExecutionException | BusinessException e) {
      throw e;
    } catch (RuntimeException e) {
      requireAlreadyFinished(batch, List.of(rowNumber), generation, e);
      return true;
    }
  }

  private void requireAlreadyFinished(
      ImportBatch batch, List<Integer> rowNumbers, Instant generation, RuntimeException cause) {
    if (!transactions.alreadyFinished(batch.getId(), rowNumbers, generation)) {
      throw cause;
    }
    logRecovered(batch, rowNumbers.size(), cause);
  }

  private static void logRecovered(ImportBatch batch, int rows, RuntimeException cause) {
    log.warn(
        "저장한 뒤 응답을 받지 못해 저장 결과를 확인하고 이어갑니다. batchId={} rows={} failureType={} sqlState={}",
        batch.getId(),
        rows,
        cause.getClass().getSimpleName(),
        LogMasking.sqlState(cause));
  }

  private ImportRowOutcome recordFailure(
      StaffPrincipal principal,
      ImportBatch batch,
      int rowNumber,
      String reason,
      boolean resultRecorded,
      Instant generation) {
    try {
      return transactions.recordFailure(
          principal, batch, rowNumber, reason, resultRecorded, generation);
    } catch (ImportRunTransactions.StaleExecutionException | BusinessException e) {
      throw e;
    } catch (RuntimeException e) {
      ImportRowOutcome saved =
          transactions
              .recordedOutcome(batch.getId(), rowNumber, reason, generation)
              .orElseThrow(() -> e);
      logRecovered(batch, 1, e);
      return saved;
    }
  }

  private ImportRunTransactions.RowDisposition writeRow(
      StaffPrincipal principal,
      ImportBatch batch,
      String sourceSystem,
      NormalizedRow normalized,
      int rowNumber,
      boolean resultRecorded,
      Long managingMembershipId,
      Instant generation) {
    for (int attempt = 1; ; attempt++) {
      try {
        return transactions.writeRow(
            principal,
            batch,
            sourceSystem,
            normalized,
            rowNumber,
            resultRecorded,
            managingMembershipId,
            generation);
      } catch (ImportRunTransactions.MatchChangedException e) {
        if (attempt == MATCH_ATTEMPTS) {
          throw e;
        }
      }
    }
  }

  private static boolean stopsRun(BusinessException e) {
    return e.getErrorCode() == ErrorCode.SUBPROCESSING_CONSENT_REQUIRED
        || e.getErrorCode() == ErrorCode.FORBIDDEN
        || e.getErrorCode() == ErrorCode.OFFICE_WRITE_RESTRICTED;
  }

  private void processRow(
      StaffPrincipal principal,
      ImportBatch batch,
      String sourceSystem,
      ParsedRow row,
      NormalizedRow normalized,
      ImportDuplicateClassifier.Session session,
      boolean resultRecorded,
      Long managingMembershipId,
      Instant generation) {
    if (normalized.hasError()) {
      recordFailure(
          principal,
          batch,
          row.rowNumber(),
          truncate(normalized.errorSummary()),
          resultRecorded,
          generation);
      return;
    }
    ImportDuplicateClassifier.Judgement judgement = session.judge(normalized);
    if (judgement.skipped()
        && recordSkipped(
            principal,
            batch,
            sourceSystem,
            row.rowNumber(),
            normalized,
            judgement,
            resultRecorded,
            generation)) {
      return;
    }
    try {
      ImportRunTransactions.RowDisposition disposition =
          writeRow(
              principal,
              batch,
              sourceSystem,
              normalized,
              row.rowNumber(),
              resultRecorded,
              managingMembershipId,
              generation);
      if (disposition == ImportRunTransactions.RowDisposition.CREATED) {
        session.markCreated(normalized);
      }
    } catch (ImportRunTransactions.StaleExecutionException e) {
      throw e;
    } catch (ImportRowRejectedException e) {
      recordFailure(
          principal, batch, row.rowNumber(), truncate(e.getMessage()), resultRecorded, generation);
    } catch (BusinessException e) {
      if (stopsRun(e)) {
        throw e;
      }
      recordFailure(
          principal, batch, row.rowNumber(), truncate(describe(e)), resultRecorded, generation);
    } catch (RuntimeException e) {
      log.warn(
          "데이터 이전 줄 처리에 실패했습니다. batchId={} row={} failureType={} sqlState={}",
          batch.getId(),
          row.rowNumber(),
          e.getClass().getSimpleName(),
          LogMasking.sqlState(e));
      ImportRowOutcome saved =
          recordFailure(
              principal,
              batch,
              row.rowNumber(),
              "SAVE_ERROR: 저장 중 오류가 발생했습니다.",
              resultRecorded,
              generation);
      if (saved == ImportRowOutcome.SUCCEEDED) {
        session.markCreated(normalized);
      }
    }
  }

  private static String stopReason(RuntimeException exception) {
    if (!(exception instanceof BusinessException blocked)) {
      return ImportRunTransactions.INTERRUPTED;
    }
    return switch (blocked.getErrorCode()) {
      case FORBIDDEN -> ImportRunTransactions.PERMISSION_REVOKED;
      case OFFICE_WRITE_RESTRICTED -> ImportRunTransactions.WRITE_RESTRICTED;
      case SUBPROCESSING_CONSENT_REQUIRED -> ImportRunTransactions.CONSENT_REQUIRED;
      default -> ImportRunTransactions.INTERRUPTED;
    };
  }

  private static String describe(BusinessException exception) {
    String fields =
        exception.getFieldErrors().stream()
            .map(item -> item.code() + "(" + item.field() + "): " + item.message())
            .collect(Collectors.joining(" / "));
    return fields.isEmpty() ? exception.getErrorCode().name() + ": 저장할 수 없는 값입니다." : fields;
  }

  private static String truncate(String text) {
    String value = text == null || text.isBlank() ? "처리에 실패했습니다." : text;
    return value.length() > REASON_MAX ? value.substring(0, REASON_MAX) : value;
  }
}
