package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportMappingItem;
import com.sairo.be.domain.migration.entity.ImportMappingVersion;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportMappingItemRepository;
import com.sairo.be.domain.migration.repository.ImportMappingVersionRepository;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Component
public class ImportFileReader {

  private final ObjectStorage objectStorage;
  private final ImportMappingVersionRepository mappingVersionRepository;
  private final ImportMappingItemRepository mappingItemRepository;

  public ImportFileReader(
      ObjectStorage objectStorage,
      ImportMappingVersionRepository mappingVersionRepository,
      ImportMappingItemRepository mappingItemRepository) {
    this.objectStorage = objectStorage;
    this.mappingVersionRepository = mappingVersionRepository;
    this.mappingItemRepository = mappingItemRepository;
  }

  public ParsedSheet readSelectedSheet(ImportBatch batch) {
    if (batch.getFileDeletedAt() != null) {
      throw new BusinessException(ErrorCode.IMPORT_FILE_DELETED);
    }
    byte[] content =
        objectStorage
            .find(batch.getFileObjectKey())
            .orElseThrow(() -> new BusinessException(ErrorCode.IMPORT_FILE_DELETED));
    return SpreadsheetParser.parse(content, batch.getFileName(), batch.getSelectedSheetName())
        .find(batch.getSelectedSheetName())
        .orElseThrow(() -> new IllegalStateException("선택한 시트를 찾을 수 없습니다."));
  }

  public ImportLoadedData loadWithLatestMapping(ImportBatch batch) {
    return load(batch, latestMapping(batch));
  }

  public ImportLoadedData loadWithCompletedMapping(ImportBatch batch) {
    return loadForPreview(batch, latestMapping(batch));
  }

  public ImportMappingVersion latestMapping(ImportBatch batch) {
    return mappingVersionRepository
        .findFirstByImportBatchIdOrderByVersionNoDesc(batch.getId())
        .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
  }

  public ImportLoadedData loadWithMapping(ImportBatch batch, Long mappingVersionId) {
    return load(batch, mappingOf(batch, mappingVersionId));
  }

  public ImportMappingVersion mappingOf(ImportBatch batch, Long mappingVersionId) {
    return mappingVersionRepository
        .findById(mappingVersionId)
        .filter(version -> version.getImportBatchId().equals(batch.getId()))
        .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
  }

  public ImportLoadedData load(ImportBatch batch, ImportMappingVersion mapping) {
    List<ImportMappingItem> items =
        mappingItemRepository.findByMappingVersionIdOrderById(mapping.getId());
    return new ImportLoadedData(batch, mapping, items, readSelectedSheet(batch));
  }

  public void requireNoSensitiveMapping(ImportMappingVersion mapping) {
    ImportLoadedData.requireNoSensitiveMapping(
        mappingItemRepository.findByMappingVersionIdOrderById(mapping.getId()));
  }

  public ImportLoadedData loadForPreview(ImportBatch batch, ImportMappingVersion mapping) {
    ImportLoadedData data = load(batch, mapping);
    return new ImportLoadedData(
        batch,
        mapping,
        withImplicitItems(batch.getTargetType(), mapping.getId(), data.items(), data.sheet()),
        data.sheet());
  }

  @Transactional
  public boolean completeMappingItems(ImportLoadedData data) {
    List<ImportMappingItem> completed =
        withImplicitItems(
            data.batch().getTargetType(), data.mapping().getId(), data.items(), data.sheet());
    if (completed.size() == data.items().size()) {
      return false;
    }
    for (ImportMappingItem item : completed.subList(data.items().size(), completed.size())) {
      mappingItemRepository.insertIfAbsent(
          data.mapping().getId(), item.getSourceColumn(), item.getTargetField());
    }
    return true;
  }

  static List<ImportMappingItem> withImplicitItems(
      ImportTargetType targetType,
      Long mappingId,
      List<ImportMappingItem> items,
      ParsedSheet sheet) {
    if (ImportTargetFields.extraInfoField(targetType) == null) {
      return items;
    }
    Set<String> covered = new HashSet<>();
    for (ImportMappingItem item : items) {
      covered.add(item.getSourceColumn());
    }
    List<ImportMappingItem> result = new ArrayList<>(items);
    for (int index = 0; index < sheet.headers().size(); index++) {
      String header = sheet.headers().get(index);
      if (covered.add(header)) {
        result.add(
            ImportMappingItem.of(
                mappingId, header, ImportMappingService.implicitTarget(sheet, index), null));
      }
    }
    return result;
  }
}
