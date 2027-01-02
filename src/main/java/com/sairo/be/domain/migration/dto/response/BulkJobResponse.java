package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

public record BulkJobResponse(
    long jobId,
    String kind,
    String status,
    int total,
    int processed,
    int succeeded,
    int unchanged,
    int failed,
    int unprocessed,
    String failureReason,
    boolean cancellable,
    boolean retryable,
    Long managingMembershipId,
    Long categoryId,
    @Schema(description = "담당자가 빈 매물만 채우는 작업이면 true") boolean onlyUnassigned,
    Long sourceBatchId,
    long createdByMembershipId,
    OffsetDateTime createdAt,
    OffsetDateTime startedAt,
    OffsetDateTime finishedAt) {}
