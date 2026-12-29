package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.response.ImportReconciliationResponse;
import com.sairo.be.domain.migration.dto.response.ImportReconciliationResponse.Amounts;
import com.sairo.be.domain.migration.dto.response.ImportReconciliationResponse.ContractGroup;
import com.sairo.be.domain.migration.dto.response.ImportReconciliationResponse.Rows;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportRowOutcome;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository.SavedContracts;
import com.sairo.be.domain.migration.repository.ImportRowCorrectionJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportRowResultRepository;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.global.security.principal.StaffPrincipal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class ImportReconciliationService {

  private static final Amounts ZERO = new Amounts(0, 0, 0);

  private record Source(long rows, Amounts amounts) {}

  private final ImportGuard guard;
  private final ImportFileReader fileReader;
  private final ImportRowNormalizer normalizer;
  private final ImportRowResultRepository rowResultRepository;
  private final ImportRowCorrectionJdbcRepository correctionRepository;
  private final ImportLinkJdbcRepository linkRepository;

  public ImportReconciliationService(
      ImportGuard guard,
      ImportFileReader fileReader,
      ImportRowNormalizer normalizer,
      ImportRowResultRepository rowResultRepository,
      ImportRowCorrectionJdbcRepository correctionRepository,
      ImportLinkJdbcRepository linkRepository) {
    this.guard = guard;
    this.fileReader = fileReader;
    this.normalizer = normalizer;
    this.rowResultRepository = rowResultRepository;
    this.correctionRepository = correctionRepository;
    this.linkRepository = linkRepository;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ImportReconciliationResponse report(StaffPrincipal principal, Long batchId) {
    ImportBatch batch = guard.find(principal.officeId(), batchId);
    long total = batch.getRowCount() == null ? 0 : batch.getRowCount();
    if (batch.getExecutedAt() == null) {
      return new ImportReconciliationResponse(
          false, false, new Rows(total, 0, 0, 0, total), 0, List.of());
    }
    long succeeded = count(batchId, ImportRowOutcome.SUCCEEDED);
    long failed = count(batchId, ImportRowOutcome.FAILED);
    long skipped = count(batchId, ImportRowOutcome.SKIPPED);
    long saved = linkRepository.countByBatch(batchId);
    List<ContractGroup> contracts =
        batch.getTargetType() == ImportTargetType.CONTRACT ? contracts(batch) : List.of();
    boolean matched =
        succeeded == saved
            && contracts.stream()
                .allMatch(
                    group ->
                        group.sourceRows() == group.savedContracts()
                            && group.source().equals(group.saved()));
    return new ImportReconciliationResponse(
        true,
        matched,
        new Rows(
            total, succeeded, failed, skipped, Math.max(0, total - succeeded - failed - skipped)),
        saved,
        contracts);
  }

  private long count(long batchId, ImportRowOutcome outcome) {
    return rowResultRepository.countByBatchIdAndResult(batchId, outcome);
  }

  private List<ContractGroup> contracts(ImportBatch batch) {
    Map<String, Source> sources = sources(batch);
    Map<String, SavedContracts> saved = new TreeMap<>();
    for (SavedContracts group : linkRepository.sumContracts(batch.getId())) {
      saved.put(group.dealType(), group);
    }
    Set<String> types = new HashSet<>(sources.keySet());
    types.addAll(saved.keySet());
    List<ContractGroup> groups = new ArrayList<>();
    for (String type : types.stream().sorted().toList()) {
      Source source = sources.getOrDefault(type, new Source(0, ZERO));
      SavedContracts row = saved.getOrDefault(type, new SavedContracts(type, 0, 0, 0, 0, 0, 0, 0));
      groups.add(
          new ContractGroup(
              type,
              source.rows(),
              row.contracts(),
              row.ended(),
              row.sellerLinked(),
              row.buyerLinked(),
              source.amounts(),
              new Amounts(row.salePrice(), row.depositAmount(), row.monthlyRentAmount())));
    }
    return groups;
  }

  private Map<String, Source> sources(ImportBatch batch) {
    Set<Integer> succeeded =
        new HashSet<>(
            rowResultRepository.findRowNumbersByResult(batch.getId(), ImportRowOutcome.SUCCEEDED));
    ImportLoadedData data =
        fileReader.loadWithCompletedMapping(batch).withSensitiveColumnsExcluded();
    Map<Integer, Map<String, String>> corrections = correctionRepository.findByBatch(batch.getId());
    Map<String, String> columns = data.columnByFieldMarked();
    Map<String, Source> sources = new TreeMap<>();
    for (ParsedRow row : data.sheet().rows()) {
      if (!succeeded.contains(row.rowNumber())) {
        continue;
      }
      Map<String, Object> values =
          normalizer
              .normalize(
                  ImportTargetType.CONTRACT,
                  data.rawByField(row, corrections.getOrDefault(row.rowNumber(), Map.of())),
                  columns)
              .values();
      Amounts amounts =
          new Amounts(
              amount(values, ImportTargetFields.CONTRACT_SALE_PRICE),
              amount(values, ImportTargetFields.CONTRACT_DEPOSIT),
              amount(values, ImportTargetFields.CONTRACT_MONTHLY_RENT));
      sources.merge(
          String.valueOf(values.get(ImportTargetFields.CONTRACT_DEAL_TYPE)),
          new Source(1, amounts),
          ImportReconciliationService::add);
    }
    return sources;
  }

  private static long amount(Map<String, Object> values, String field) {
    return values.get(field) instanceof Number number ? number.longValue() : 0;
  }

  private static Source add(Source left, Source right) {
    return new Source(
        left.rows() + right.rows(),
        new Amounts(
            left.amounts().salePrice() + right.amounts().salePrice(),
            left.amounts().depositAmount() + right.amounts().depositAmount(),
            left.amounts().monthlyRentAmount() + right.amounts().monthlyRentAmount()));
  }
}
