package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.response.ImportBatchDetailResponse;
import com.sairo.be.domain.migration.dto.response.ImportBatchListResponse;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.entity.ImportRowOutcome;
import com.sairo.be.domain.migration.entity.ImportSkipReason;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.mapper.ImportBatchMapper;
import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository.RowCounts;
import com.sairo.be.domain.migration.repository.ImportBatchRepository;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository.MarkedRows;
import com.sairo.be.domain.migration.repository.ImportRowResultRepository;
import com.sairo.be.domain.migration.repository.ImportSupportLinkRepository;
import com.sairo.be.domain.migration.repository.ImportSupportLinkRepository.ActiveRequest;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.access.LaunchAccess;
import com.sairo.be.global.support.PageQuery;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class ImportQueryService {

  public static final int LIST_LIMIT = 100;

  private static final RowCounts NO_ROWS = new RowCounts(0, 0, 0);

  private final ImportGuard guard;
  private final ImportMonthlyPolicy monthlyPolicy;
  private final ImportBatchRepository batchRepository;
  private final ImportBatchJdbcRepository jdbcRepository;
  private final ImportRowResultRepository rowResultRepository;
  private final ImportSupportLinkRepository supportLinkRepository;
  private final ImportLargeUploadPolicy largeUploadPolicy;
  private final ImportLinkJdbcRepository linkRepository;

  private final ImportNewFields newFields;
  private final ImportSessionPolicy sessionPolicy;
  private final GoogleSheetsPolicy googleSheetsPolicy;
  private final LaunchAccess launchAccess;
  private final ImportWriteGate writeGate;

  public ImportQueryService(
      ImportGuard guard,
      ImportMonthlyPolicy monthlyPolicy,
      ImportBatchRepository batchRepository,
      ImportBatchJdbcRepository jdbcRepository,
      ImportRowResultRepository rowResultRepository,
      ImportSupportLinkRepository supportLinkRepository,
      ImportLargeUploadPolicy largeUploadPolicy,
      ImportNewFields newFields,
      ImportSessionPolicy sessionPolicy,
      GoogleSheetsPolicy googleSheetsPolicy,
      LaunchAccess launchAccess,
      ImportWriteGate writeGate,
      ImportLinkJdbcRepository linkRepository) {
    this.linkRepository = linkRepository;
    this.launchAccess = launchAccess;
    this.writeGate = writeGate;
    this.googleSheetsPolicy = googleSheetsPolicy;
    this.sessionPolicy = sessionPolicy;
    this.newFields = newFields;
    this.largeUploadPolicy = largeUploadPolicy;
    this.guard = guard;
    this.monthlyPolicy = monthlyPolicy;
    this.batchRepository = batchRepository;
    this.jdbcRepository = jdbcRepository;
    this.rowResultRepository = rowResultRepository;
    this.supportLinkRepository = supportLinkRepository;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ImportBatchListResponse list(StaffPrincipal principal) {
    return list(principal, null);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ImportBatchListResponse list(StaffPrincipal principal, PageQuery pageQuery) {
    if (pageQuery == null) {
      return recent(principal, PageRequest.of(0, LIST_LIMIT), null, 0);
    }
    long total =
        switch (principal.role()) {
          case OWNER -> batchRepository.countByOfficeId(principal.officeId());
          case AGENT ->
              batchRepository.countByOfficeIdAndUploadedByMembershipId(
                  principal.officeId(), principal.membershipId());
          case DEPUTY ->
              batchRepository.countByOfficeIdAndUploadedByMembershipIdAndTargetTypeNot(
                  principal.officeId(), principal.membershipId(), ImportTargetType.CONTRACT);
        };
    long offset = (long) pageQuery.page() * pageQuery.size();
    if (offset >= total) {
      return new ImportBatchListResponse(
          List.of(),
          monthlyPolicy.remaining(principal.officeId()),
          monthlyPolicy.unlimited(),
          pageQuery.page(),
          pageQuery.size(),
          total,
          false,
          targetTypes(principal),
          sessionPolicy.enabled(),
          sessionPolicy.maxFiles(),
          newFields.allowsSheetFiles() ? true : null,
          largeUploadPolicy.describe(),
          googleSheets(principal));
    }
    return recent(principal, PageRequest.of(pageQuery.page(), pageQuery.size()), pageQuery, total);
  }

  private ImportBatchListResponse.GoogleSheets googleSheets(StaffPrincipal principal) {
    ImportBatchListResponse.GoogleSheets settings = googleSheetsPolicy.describe();
    return settings != null
            && launchAccess.availability().customerIntake()
            && writeGate.officeWritable(principal.officeId())
        ? settings
        : null;
  }

  private ImportBatchListResponse recent(
      StaffPrincipal principal, PageRequest request, PageQuery pageQuery, long total) {
    List<ImportBatch> batches =
        switch (principal.role()) {
          case OWNER -> batchRepository.findRecent(principal.officeId(), request);
          case AGENT ->
              batchRepository.findByOfficeIdAndUploadedByMembershipIdOrderByIdDesc(
                  principal.officeId(), principal.membershipId(), request);
          case DEPUTY ->
              batchRepository.findByOfficeIdAndUploadedByMembershipIdAndTargetTypeNotOrderByIdDesc(
                  principal.officeId(),
                  principal.membershipId(),
                  ImportTargetType.CONTRACT,
                  request);
        };
    List<ImportBatchListResponse.Item> items = toItems(batches);
    if (pageQuery == null) {
      return new ImportBatchListResponse(
          items,
          monthlyPolicy.remaining(principal.officeId()),
          monthlyPolicy.unlimited(),
          targetTypes(principal),
          sessionPolicy.enabled(),
          sessionPolicy.maxFiles(),
          newFields.allowsSheetFiles() ? true : null,
          largeUploadPolicy.describe(),
          googleSheets(principal));
    }
    boolean hasNext = (long) pageQuery.page() * pageQuery.size() + items.size() < total;
    return new ImportBatchListResponse(
        items,
        monthlyPolicy.remaining(principal.officeId()),
        monthlyPolicy.unlimited(),
        pageQuery.page(),
        pageQuery.size(),
        total,
        hasNext,
        targetTypes(principal),
        sessionPolicy.enabled(),
        sessionPolicy.maxFiles(),
        newFields.allowsSheetFiles() ? true : null,
        largeUploadPolicy.describe(),
        googleSheets(principal));
  }

  public List<ImportBatchListResponse.Item> toItems(List<ImportBatch> batches) {
    Map<Long, ActiveRequest> support =
        supportLinkRepository.findActiveByBatchIds(
            batches.stream().map(ImportBatch::getId).toList());
    Map<Long, RowCounts> running =
        jdbcRepository.countRows(
            batches.stream()
                .filter(batch -> batch.getStatus() == ImportBatchStatus.EXECUTING)
                .map(ImportBatch::getId)
                .toList());
    return batches.stream()
        .map(
            batch ->
                ImportBatchMapper.toListItem(
                    batch,
                    support.get(batch.getId()),
                    batch.getStatus() == ImportBatchStatus.EXECUTING
                        ? running.getOrDefault(batch.getId(), NO_ROWS)
                        : null))
        .toList();
  }

  private List<String> targetTypes(StaffPrincipal principal) {
    return Stream.of(ImportTargetType.values())
        .filter(newFields::allows)
        .filter(type -> type != ImportTargetType.CONTRACT || principal.role() != StaffRole.DEPUTY)
        .map(Enum::name)
        .toList();
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ImportBatchDetailResponse detail(StaffPrincipal principal, Long batchId) {
    ImportBatch batch = guard.find(principal.officeId(), batchId);
    ImportBatchDetailResponse.Counts counts = counts(batch);
    ImportBatchDetailResponse.CancelSummary cancelSummary = null;
    if (batch.getStatus() == ImportBatchStatus.CANCELLED && batch.getCancelledCount() != null) {
      cancelSummary =
          new ImportBatchDetailResponse.CancelSummary(
              batch.getCancelledCount(),
              ImportBatchMapper.toNotCancelled(jdbcRepository.findNotCancelled(batchId)));
    }
    return ImportBatchMapper.toDetail(
        batch,
        jdbcRepository.findSheets(batchId),
        counts,
        cancelSummary,
        supportLinkRepository.findActive(batchId).isPresent(),
        needsCheck(batch));
  }

  private ImportBatchDetailResponse.NeedsCheck needsCheck(ImportBatch batch) {
    if (batch.getSucceededCount() == null
        || batch.getStatus() == ImportBatchStatus.EXECUTING
        || batch.getStatus() == ImportBatchStatus.CANCELLED) {
      return null;
    }
    if (batch.getTargetType() == ImportTargetType.CONTRACT) {
      return new ImportBatchDetailResponse.NeedsCheck(
          null,
          null,
          (long) linkRepository.findContractRowsToLink(batch.getId()).size(),
          linkRepository.countContractsWithNameOnly(batch.getId()));
    }
    if (batch.getTargetType() != ImportTargetType.PROPERTY
        || !linkRepository.mapsPropertyDeal(batch.getId())) {
      return null;
    }
    MarkedRows marked = linkRepository.countMarked(batch.getId());
    return new ImportBatchDetailResponse.NeedsCheck(
        marked.managerUnresolved(), marked.dealNotSaved(), null, null);
  }

  private ImportBatchDetailResponse.Counts counts(ImportBatch batch) {
    long total = batch.getRowCount() == null ? 0 : batch.getRowCount();
    if (batch.getStatus() == ImportBatchStatus.EXECUTING) {
      long succeeded =
          rowResultRepository.countByBatchIdAndResult(batch.getId(), ImportRowOutcome.SUCCEEDED);
      long failed =
          rowResultRepository.countByBatchIdAndResult(batch.getId(), ImportRowOutcome.FAILED);
      return counts(batch.getId(), total, succeeded, failed);
    }
    if (batch.getSucceededCount() == null || batch.getFailedCount() == null) {
      return null;
    }
    return counts(batch.getId(), total, batch.getSucceededCount(), batch.getFailedCount());
  }

  private ImportBatchDetailResponse.Counts counts(
      long batchId, long total, long succeeded, long failed) {
    Map<ImportSkipReason, Long> byReason = new EnumMap<>(ImportSkipReason.class);
    for (Object[] row : rowResultRepository.countSkippedByReason(batchId)) {
      byReason.put((ImportSkipReason) row[0], (Long) row[1]);
    }
    ImportBatchDetailResponse.SkippedByReason breakdown =
        new ImportBatchDetailResponse.SkippedByReason(
            byReason.getOrDefault(ImportSkipReason.ALREADY_IMPORTED, 0L),
            byReason.getOrDefault(ImportSkipReason.DUPLICATE_IN_FILE, 0L),
            byReason.getOrDefault(ImportSkipReason.DUPLICATE_EXISTING, 0L));
    long skipped =
        breakdown.alreadyImported() + breakdown.duplicateInFile() + breakdown.duplicateExisting();
    return new ImportBatchDetailResponse.Counts(
        total,
        succeeded,
        failed,
        skipped,
        Math.max(0, total - succeeded - failed - skipped),
        breakdown);
  }
}
