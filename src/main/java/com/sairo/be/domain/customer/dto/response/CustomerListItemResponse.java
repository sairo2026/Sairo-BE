package com.sairo.be.domain.customer.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public record CustomerListItemResponse(
    Long customerId,
    String name,
    boolean isCorporation,
    @Schema(nullable = true) String phone,
    List<String> roles,
    @Schema(nullable = true) OffsetDateTime deletedAt,
    OffsetDateTime updatedAt,
    Long officeId,
    OffsetDateTime createdAt,
    Long version,
    @Schema(nullable = true, description = "가장 늦은 상담 시각") OffsetDateTime lastContactAt,
    @Schema(nullable = true, description = "끝나지 않은 재연락 업무 가운데 가장 이른 예정일. 지난 날짜일 수 있다")
        LocalDate nextContactOn) {}
