package com.sairo.be.domain.migration.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;

@Schema(description = "소유·점유 대조표 한 행의 명시적인 원본 키와 기간. 번호는 앞자리 0을 보존하는 문자열이다.")
public record RelationRecoveryRequest(
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, maxLength = 100) String sourceSystem,
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, maxLength = 200) String relationSourceId,
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, maxLength = 200) String propertySourceId,
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, maxLength = 200) String customerSourceId,
    @Schema(
            requiredMode = Schema.RequiredMode.REQUIRED,
            allowableValues = {"OWNER", "OCCUPANT"})
        String role,
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate startDate,
    @Schema(nullable = true, description = "시작일 이상. 종료일도 기간에 포함된다.") LocalDate endDate) {

  @Schema(name = "RelationRecoveryConfirmation")
  public record Confirmation(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) RelationRecoveryRequest relation,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED, format = "uuid") String previewToken,
      @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              allowableValues = {"true"})
          boolean confirm) {}
}
