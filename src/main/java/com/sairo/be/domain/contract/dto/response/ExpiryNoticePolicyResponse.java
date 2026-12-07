package com.sairo.be.domain.contract.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public record ExpiryNoticePolicyResponse(
    @Schema(description = "만기까지 남은 일수가 이 값 이하가 되는 단계마다 계약당 한 번 알린다. 큰 값부터 내림차순이다.")
        List<Integer> leadDays,
    @Schema(description = "설정하지 않았을 때 쓰는 기본 단계다.") List<Integer> defaultLeadDays,
    @Schema(description = "사무소가 직접 설정했으면 true, 기본값이면 false다.") boolean custom) {}
