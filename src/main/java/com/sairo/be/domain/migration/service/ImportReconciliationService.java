package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.response.ImportReconciliationResponse;
import com.sairo.be.domain.migration.dto.response.ImportReconciliationResponse.Amounts;
import com.sairo.be.domain.migration.dto.response.ImportReconciliationResponse.ContractGroup;
import com.sairo.be.domain.migration.dto.response.ImportReconciliationResponse.Customers;
import com.sairo.be.domain.migration.dto.response.ImportReconciliationResponse.Managers;
import com.sairo.be.domain.migration.dto.response.ImportReconciliationResponse.OfferGroup;
import com.sairo.be.domain.migration.dto.response.ImportReconciliationResponse.Rows;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportRowOutcome;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository.MarkedRows;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository.SavedContracts;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository.SavedOffers;
import com.sairo.be.domain.migration.repository.ImportRowCorrectionJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportRowResultRepository;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.global.security.StaffPrincipal;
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

  private record Sources(Map<String, Source> deals, long named) {}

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
    long succeeded = count(batchId, ImportRowOutcome.SUCCEEDED);
    long failed = count(batchId, ImportRowOutcome.FAILED);
    long skipped = count(batchId, ImportRowOutcome.SKIPPED);
    long saved = linkRepository.countByBatch(batchId);
    Rows rows =
        new Rows(
            total, succeeded, failed, skipped, Math.max(0, total - succeeded - failed - skipped));
    if (batch.getExecutedAt() == null) {
      return new ImportReconciliationResponse(
          false, false, rows, saved, List.of(), List.of(), null, null, null);
    }
    List<ContractGroup> contracts = List.of();
    Customers customers = null;
    long savedWithoutCustomer = 0;
    if (batch.getTargetType() == ImportTargetType.CONTRACT) {
      List<Integer> toLink = linkRepository.findContractRowsToLink(batchId);
      savedWithoutCustomer = toLink.size();
      contracts = contracts(batch, toLink);
      customers =
          new Customers(savedWithoutCustomer, linkRepository.countContractsWithNameOnly(batchId));
    }
    List<OfferGroup> offers = List.of();
    Managers managers = null;
    Long dealNotSaved = null;
    if (batch.getTargetType() == ImportTargetType.PROPERTY
        && linkRepository.mapsPropertyDeal(batchId)) {
      Sources sources = sources(batch, List.of());
      offers = offers(batchId, sources.deals());
      MarkedRows marked = linkRepository.countMarked(batchId);
      managers =
          new Managers(
              sources.named(),
              linkRepository.countNamedManagers(batchId),
              marked.managerUnresolved(),
              marked.managerNotFound(),
              marked.managerAmbiguous(),
              marked.managerUnavailable());
      dealNotSaved = marked.dealNotSaved();
    }
    boolean matched =
        succeeded + savedWithoutCustomer == saved
            && savedWithoutCustomer == 0
            && (managers == null || managers.sourceRows() == managers.savedRows())
            && (dealNotSaved == null || dealNotSaved == 0)
            && offers.stream()
                .allMatch(
                    group ->
                        group.sourceRows() == group.savedOffers()
                            && group.source().equals(group.saved()))
            && contracts.stream()
                .allMatch(
                    group ->
                        group.sourceRows() == group.savedContracts()
                            && group.source().equals(group.saved()));
    return new ImportReconciliationResponse(
        true, matched, rows, saved, contracts, offers, managers, dealNotSaved, customers);
  }

  private List<OfferGroup> offers(long batchId, Map<String, Source> sources) {
    Map<String, SavedOffers> saved = new TreeMap<>();
    for (SavedOffers group : linkRepository.sumOffers(batchId)) {
      saved.put(group.dealType(), group);
    }
    Set<String> types = new HashSet<>(sources.keySet());
    types.addAll(saved.keySet());
    return types.stream()
        .sorted()
        .map(
            type -> {
              Source source = sources.getOrDefault(type, new Source(0, ZERO));
              SavedOffers row = saved.getOrDefault(type, new SavedOffers(type, 0, 0, 0, 0));
              return new OfferGroup(
                  type,
                  source.rows(),
                  row.offers(),
                  source.amounts(),
                  new Amounts(row.salePrice(), row.depositAmount(), row.monthlyRentAmount()));
            })
        .toList();
  }

  private long count(long batchId, ImportRowOutcome outcome) {
    return rowResultRepository.countByBatchIdAndResult(batchId, outcome);
  }

  private List<ContractGroup> contracts(ImportBatch batch, List<Integer> toLink) {
    Map<String, Source> sources = sources(batch, toLink).deals();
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

  private Sources sources(ImportBatch batch, List<Integer> savedWithoutCustomer) {
    boolean contract = batch.getTargetType() == ImportTargetType.CONTRACT;
    Set<Integer> succeeded =
        new HashSet<>(
            rowResultRepository.findRowNumbersByResult(batch.getId(), ImportRowOutcome.SUCCEEDED));
    succeeded.addAll(savedWithoutCustomer);
    ImportLoadedData data =
        fileReader.loadWithCompletedMapping(batch).withSensitiveColumnsExcluded();
    Map<Integer, Map<String, String>> corrections = correctionRepository.findByBatch(batch.getId());
    Map<String, String> columns = data.columnByFieldMarked();
    Map<String, Source> sources = new TreeMap<>();
    long named = 0;
    for (ParsedRow row : data.sheet().rows()) {
      if (!succeeded.contains(row.rowNumber())) {
        continue;
      }
      Map<String, Object> values =
          normalizer
              .normalize(
                  batch.getTargetType(),
                  data.rawByField(row, corrections.getOrDefault(row.rowNumber(), Map.of())),
                  columns)
              .values();
      if (values.get(ImportTargetFields.PROPERTY_MANAGER_NAME) != null) {
        named++;
      }
      Object dealType =
          values.get(
              contract
                  ? ImportTargetFields.CONTRACT_DEAL_TYPE
                  : ImportTargetFields.PROPERTY_DEAL_TYPE);
      if (!contract && dealType == null) {
        continue;
      }
      Amounts amounts =
          contract
              ? new Amounts(
                  amount(values, ImportTargetFields.CONTRACT_SALE_PRICE),
                  amount(values, ImportTargetFields.CONTRACT_DEPOSIT),
                  amount(values, ImportTargetFields.CONTRACT_MONTHLY_RENT))
              : new Amounts(
                  amount(values, ImportTargetFields.PROPERTY_SALE_PRICE),
                  amount(values, ImportTargetFields.PROPERTY_DEPOSIT),
                  amount(values, ImportTargetFields.PROPERTY_MONTHLY_RENT));
      sources.merge(
          String.valueOf(dealType), new Source(1, amounts), ImportReconciliationService::add);
    }
    return new Sources(sources, named);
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
