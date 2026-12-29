package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "구글 시트로 만든 이전 건")
public record GoogleSheetImportResponse(
    ImportBatchStatusResponse batch,
    @Schema(description = "구글에 준 권한을 풀었으면 true. false면 화면에서 다시 푼다") boolean accessRevoked) {}
