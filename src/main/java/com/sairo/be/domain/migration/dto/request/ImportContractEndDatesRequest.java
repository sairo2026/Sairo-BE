package com.sairo.be.domain.migration.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public record ImportContractEndDatesRequest(
    @Schema(allowableValues = "TERM", description = "TERM은 임대는 만기일, 매매는 잔금일") String source,
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "직원이 고른 줄 번호. 하나 이상")
        List<Integer> rowNumbers) {}
