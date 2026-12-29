package com.sairo.be.domain.visit.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public record AccessApprovalHistoryItem(
    Long approvalId,
    Long propertyId,
    String approverType,
    String approverName,
    String approverPhone,
    String approvalRole,
    OffsetDateTime validFrom,
    OffsetDateTime validUntil,
    String source,
    @Schema(nullable = true, deprecated = true, description = "내부 번호라 값을 돌려주지 않으며 항상 null이다")
        Long recordedByMembershipId,
    OffsetDateTime recordedAt,
    OffsetDateTime confirmedAt,
    String recordedByName,
    List<Object> timeSlots,
    OffsetDateTime revokedAt,
    String revocationReason,
    OffsetDateTime revocationRecordedAt,
    @Schema(nullable = true, deprecated = true, description = "내부 번호라 값을 돌려주지 않으며 항상 null이다")
        Long revokedByUserId) {}
