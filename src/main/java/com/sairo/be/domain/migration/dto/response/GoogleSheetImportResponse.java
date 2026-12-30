package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "구글 시트로 만든 이전 건")
public record GoogleSheetImportResponse(
    ImportBatchStatusResponse batch,
    @Schema(
            description =
                "이 요청에서 구글 권한을 푼 것을 확인했으면 true. 풀지 못했거나 이미 만든 건을 돌려준 요청이면 false이고 화면에서 푼다")
        boolean accessRevoked) {}
