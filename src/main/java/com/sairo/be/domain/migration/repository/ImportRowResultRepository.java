package com.sairo.be.domain.migration.repository;

import com.sairo.be.domain.migration.entity.ImportRowOutcome;
import com.sairo.be.domain.migration.entity.ImportRowResult;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ImportRowResultRepository extends JpaRepository<ImportRowResult, Long> {

  Optional<ImportRowResult> findByBatchIdAndSourceRowNumber(Long batchId, Integer sourceRowNumber);

  long countByBatchIdAndResult(Long batchId, ImportRowOutcome result);

  @Query(
      "select count(r) > 0 from ImportRowResult r"
          + " where r.batchId = :batchId and r.updatedAt >= :since")
  boolean existsUpdatedSince(
      @Param("batchId") Long batchId, @Param("since") java.time.Instant since);

  @Query(
      "select r.sourceRowNumber from ImportRowResult r"
          + " where r.batchId = :batchId and r.result <> 'FAILED'")
  List<Integer> findFinishedRowNumbers(@Param("batchId") Long batchId);

  @Query(
      "select r.sourceRowNumber from ImportRowResult r"
          + " where r.batchId = :batchId and r.result = :result")
  List<Integer> findRowNumbersByResult(
      @Param("batchId") Long batchId, @Param("result") ImportRowOutcome result);

  @Query(
      "select r.sourceRowNumber from ImportRowResult r"
          + " where r.batchId = :batchId and r.result = :result and r.updatedAt >= :since")
  List<Integer> findRowNumbersByResultSince(
      @Param("batchId") Long batchId,
      @Param("result") ImportRowOutcome result,
      @Param("since") java.time.Instant since);

  @Query("select r.sourceRowNumber from ImportRowResult r where r.batchId = :batchId")
  List<Integer> findRecordedRowNumbers(@Param("batchId") Long batchId);

  @Query(
      "select r.skipReason, count(r) from ImportRowResult r"
          + " where r.batchId = :batchId and r.result = 'SKIPPED' group by r.skipReason")
  List<Object[]> countSkippedByReason(@Param("batchId") Long batchId);

  @Query(
      "select r from ImportRowResult r where r.batchId = :batchId and r.result = 'FAILED'"
          + " order by r.sourceRowNumber")
  List<ImportRowResult> findFailed(@Param("batchId") Long batchId);

  Page<ImportRowResult> findByBatchId(Long batchId, Pageable pageable);

  Page<ImportRowResult> findByBatchIdAndResult(
      Long batchId, ImportRowOutcome result, Pageable pageable);
}
