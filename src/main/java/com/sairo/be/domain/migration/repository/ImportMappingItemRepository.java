package com.sairo.be.domain.migration.repository;

import com.sairo.be.domain.migration.entity.ImportMappingItem;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ImportMappingItemRepository extends JpaRepository<ImportMappingItem, Long> {

  List<ImportMappingItem> findByMappingVersionIdOrderById(Long mappingVersionId);

  @Modifying
  @Query(
      value =
          "INSERT INTO import_mapping_item (mapping_version_id, source_column, target_field)"
              + " VALUES (:versionId, :column, :target)"
              + " ON CONFLICT (mapping_version_id, source_column) DO NOTHING",
      nativeQuery = true)
  int insertIfAbsent(
      @Param("versionId") Long versionId,
      @Param("column") String column,
      @Param("target") String target);
}
