package com.sairo.be.domain.property.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public record PropertyDuplicateCheckResponse(
    List<Match> matches,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(nullable = true, description = "업무 범위를 좁힌 사무소의 직원에게만 온다. 볼 수 없는 기록과 겹치면 true")
        Boolean otherManagerOverlap,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) String overlapMessage) {

  public record Match(
      Long propertyId,
      @Schema(nullable = true) String address,
      @Schema(nullable = true) String addressDetail,
      String categoryName,
      String registrationStage) {}
}
