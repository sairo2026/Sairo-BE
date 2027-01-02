package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

public record ImportContractEndDatesResponse(
    int applied, @Schema(description = "고른 줄 가운데 쓸 날짜가 없거나 이미 정해져 바꾸지 않은 줄 수") int skipped) {}
