package com.sairo.be.domain.migration.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

public record ImportUploadCompleteRequest(
    @Schema(nullable = true, description = "failureCode가 SHEET_REQUIRED일 때 고른 시트")
        String sheetName) {}
