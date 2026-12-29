package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public record ExportScheduleResponse(
    boolean saved,
    boolean enabled,
    @Schema(
            nullable = true,
            allowableValues = {"MONTHLY", "QUARTERLY"})
        String frequency,
    List<String> tables,
    @Schema(nullable = true) OffsetDateTime nextRunAt,
    @Schema(nullable = true) Long scheduledByMembershipId,
    @Schema(
            nullable = true,
            allowableValues = {
              "OWNER_STOPPED",
              "OWNER_CHANGED",
              "OFFICE_RESTRICTED",
              "OFFICE_CLOSED"
            })
        String stoppedReason,
    long version,
    @Schema(nullable = true) LastRun lastRun) {

  public record LastRun(
      long exportId,
      @Schema(allowableValues = {"PENDING", "COMPLETED", "FAILED", "CANCELLED"}) String status,
      List<String> tables,
      OffsetDateTime scheduledFor,
      @Schema(nullable = true) OffsetDateTime completedAt,
      OffsetDateTime fileExpiresAt,
      @Schema(nullable = true) String failureReason,
      boolean downloadable,
      boolean retryable) {}
}
