package com.sairo.be.domain.migration.mapper;

import com.sairo.be.domain.migration.dto.response.ImportUploadResponse;
import com.sairo.be.domain.migration.repository.ImportUploadRepository.Upload;
import com.sairo.be.global.support.TimeRules;
import java.time.Duration;
import java.util.List;

public final class ImportUploadMapper {

  private ImportUploadMapper() {}

  public static ImportUploadResponse toResponse(
      Upload upload, List<Integer> receivedParts, Duration idleLimit) {
    boolean waiting = upload.uploading() || upload.retryable();
    return new ImportUploadResponse(
        upload.id(),
        upload.sessionId(),
        upload.fileName(),
        upload.targetType().name(),
        upload.status(),
        upload.fileSize(),
        upload.partBytes(),
        upload.partCount(),
        receivedParts,
        upload.totalRows(),
        upload.totalFiles(),
        upload.createdFiles(),
        upload.createdRows(),
        upload.failureCode(),
        upload.retryable(),
        waiting ? TimeRules.toDisplayOffset(upload.updatedAt().plus(idleLimit)) : null,
        TimeRules.toDisplayOffset(upload.createdAt()),
        upload.selectedSheet(),
        upload.sheetNames());
  }
}
