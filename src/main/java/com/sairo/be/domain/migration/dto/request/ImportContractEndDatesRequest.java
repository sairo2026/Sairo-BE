package com.sairo.be.domain.migration.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public record ImportContractEndDatesRequest(
    @Schema(allowableValues = "TERM", description = "TERM은 임대는 만기일, 매매는 잔금일") String source,
    @Schema(nullable = true, description = "고른 줄 번호. 비우면 쓸 수 있는 실패한 줄 전체")
        List<Integer> rowNumbers) {}
