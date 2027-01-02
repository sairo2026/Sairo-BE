package com.sairo.be.domain.migration.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

public record ImportUploadCreateRequest(
    String fileName,
    Long size,
    @Schema(description = "파일 전체의 소문자 64자리 SHA-256") String sha256,
    String targetType,
    @Schema(nullable = true, description = "없으면 새 묶음을 만든다") Long sessionId,
    @Schema(nullable = true, deprecated = true, description = "보내면 400이다. 시트는 complete에서 고른다")
        String sheetName,
    @Schema(nullable = true, description = "이미 올린 파일을 사용자가 확인하고 다시 올릴 때만 true")
        Boolean confirmDuplicate) {}
