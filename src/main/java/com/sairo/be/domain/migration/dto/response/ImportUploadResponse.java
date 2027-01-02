package com.sairo.be.domain.migration.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public record ImportUploadResponse(
    long uploadId,
    long sessionId,
    String fileName,
    String targetType,
    @Schema(allowableValues = {"UPLOADING", "SPLITTING", "COMPLETED", "FAILED", "CANCELLED"})
        String status,
    long size,
    int partBytes,
    int partCount,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(nullable = true, description = "올리기 하나를 조회할 때만 온다")
        List<Integer> receivedParts,
    @Schema(nullable = true) Integer totalRows,
    @Schema(nullable = true) Integer totalFiles,
    int createdFiles,
    int createdRows,
    @Schema(
            nullable = true,
            allowableValues = {
              "CONTENT_MISMATCH",
              "UNSUPPORTED_FILE",
              "ENCRYPTED_FILE",
              "TOO_LARGE",
              "SESSION_FULL",
              "XLSX_TOO_LARGE",
              "NO_ROWS",
              "PERMISSION_REVOKED",
              "SHEET_REQUIRED",
              "INTERNAL_ERROR"
            })
        String failureCode,
    boolean retryable,
    @Schema(nullable = true, description = "이때까지 이어서 보내지 않으면 받은 조각을 지운다") OffsetDateTime expiresAt,
    OffsetDateTime createdAt,
    @Schema(nullable = true, description = "가져올 시트") String selectedSheetName,
    @Schema(nullable = true, description = "SHEET_REQUIRED일 때 고를 수 있는, 줄이 있는 시트")
        List<String> sheetNames) {}
