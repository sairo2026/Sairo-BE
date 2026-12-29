package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public record ExportResultResponse(
    Long exportId,
    String status,
    @Schema(nullable = true) String downloadUrl,
    @Schema(nullable = true) OffsetDateTime expiresAt,
    OffsetDateTime fileExpiresAt,
    @Schema(nullable = true) String failureReason,
    List<String> tables,
    @Schema(nullable = true) LocalDate from,
    @Schema(nullable = true) LocalDate to,
    boolean cancellable,
    boolean retryable,
    boolean scheduled) {}
