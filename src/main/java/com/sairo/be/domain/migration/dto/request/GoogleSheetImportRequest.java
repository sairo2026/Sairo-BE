package com.sairo.be.domain.migration.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

public record GoogleSheetImportRequest(
    @Schema(description = "구글 선택 창에서 고른 시트의 id") String fileId,
    @Schema(
            accessMode = Schema.AccessMode.WRITE_ONLY,
            description = "drive.file 범위로 방금 받은 접근 토큰. 이 요청에만 쓰고 저장하지 않는다")
        String accessToken,
    String targetType,
    @Schema(nullable = true, description = "넣을 묶음. 비우면 묶음 없이 만든다") Long sessionId) {

  @Override
  public String toString() {
    return "GoogleSheetImportRequest";
  }
}
