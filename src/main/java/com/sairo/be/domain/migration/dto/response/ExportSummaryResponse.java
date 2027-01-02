package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

public record ExportSummaryResponse(
    @Schema(nullable = true) OffsetDateTime lastCompletedAt, int inProgress) {}
