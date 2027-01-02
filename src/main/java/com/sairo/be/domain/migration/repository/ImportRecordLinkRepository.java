package com.sairo.be.domain.migration.repository;

import com.sairo.be.domain.migration.entity.ImportRecordLink;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface ImportRecordLinkRepository extends JpaRepository<ImportRecordLink, Long> {

  String TARGET_MISSING =
      """
       AND CASE l.target_entity_type
           WHEN 'CUSTOMER' THEN NOT EXISTS (
             SELECT 1 FROM customer t WHERE t.id = l.target_entity_id)
           WHEN 'PROPERTY' THEN NOT EXISTS (
             SELECT 1 FROM property t WHERE t.id = l.target_entity_id)
           ELSE false END
      """;

  Optional<ImportRecordLink> findByOfficeIdAndSourceSystemAndSourceTypeAndSourceId(
      Long officeId, String sourceSystem, ImportTargetType sourceType, String sourceId);

  List<ImportRecordLink> findByOfficeIdAndSourceSystemAndSourceTypeAndSourceIdIn(
      Long officeId, String sourceSystem, ImportTargetType sourceType, Collection<String> ids);

  List<ImportRecordLink> findByBatchIdOrderByIdDesc(Long batchId);

  boolean existsByBatchId(Long batchId);

  @Query(
      nativeQuery = true,
      value = "SELECT l.id FROM import_record_link l WHERE l.id IN (:ids)" + TARGET_MISSING)
  List<Long> findIdsWithoutTarget(Collection<Long> ids);

  @Modifying
  @Query(
      nativeQuery = true,
      value = "DELETE FROM import_record_link l WHERE l.id = :id" + TARGET_MISSING)
  int deleteWithoutTarget(Long id);
}
