package com.sairo.be.domain.migration.dto.response;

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
    Long sourceBatchId,
    long createdByMembershipId,
    OffsetDateTime createdAt,
    OffsetDateTime startedAt,
    OffsetDateTime finishedAt) {}
