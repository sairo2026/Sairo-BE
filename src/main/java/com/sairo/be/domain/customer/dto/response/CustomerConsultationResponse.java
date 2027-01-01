package com.sairo.be.domain.customer.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

public record CustomerConsultationResponse(
    Long consultationId,
    Long customerId,
    OffsetDateTime occurredAt,
    Long authorMembershipId,
    String content,
    String consultationType,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    Long version,
    Long officeId,
    @Schema(
            nullable = true,
            allowableValues = {"PHONE", "SMS", "MESSENGER", "IN_PERSON"})
        String contactMethod) {}
