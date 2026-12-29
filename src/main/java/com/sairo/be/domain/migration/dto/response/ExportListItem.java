package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public record ExportListItem(
    Long exportId,
    String scope,
    String status,
    OffsetDateTime createdAt,
    OffsetDateTime fileExpiresAt,
    List<String> tables,
    @Schema(nullable = true) LocalDate from,
    @Schema(nullable = true) LocalDate to,
    @Schema(nullable = true) String failureReason,
    boolean cancellable,
    boolean retryable,
    long createdByMembershipId,
    boolean scheduled) {}
