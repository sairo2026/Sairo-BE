package com.sairo.be.domain.migration.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

public record ImportSheetFileRequest(
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String sheetName,
    @Schema(
            requiredMode = Schema.RequiredMode.REQUIRED,
            allowableValues = {"CUSTOMER", "PROPERTY", "CONTRACT"})
        String targetType) {}
