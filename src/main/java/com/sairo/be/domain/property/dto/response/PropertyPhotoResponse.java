package com.sairo.be.domain.property.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

public record PropertyPhotoResponse(
    Long photoId,
    @Schema(description = "사진을 구분하는 값이다. 저장 위치가 아니다.") String objectKey,
    @Schema(nullable = true) String description,
    int sortOrder,
    String url,
    OffsetDateTime urlExpiresAt,
    Long officeId,
    OffsetDateTime updatedAt,
    Long version) {}
