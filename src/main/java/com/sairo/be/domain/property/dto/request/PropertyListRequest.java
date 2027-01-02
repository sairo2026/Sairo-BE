package com.sairo.be.domain.property.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.LocalDate;

public record PropertyListRequest(
    String keyword,
    Long categoryId,
    String dealType,
    Long priceMin,
    Long priceMax,
    String areaType,
    BigDecimal areaMin,
    BigDecimal areaMax,
    Long managingMembershipId,
    String registrationStage,
    Boolean archived,
    String sort,
    String searchScope,
    String region,
    String moveInType,
    LocalDate moveInBy,
    @Schema(
            description =
                "AVAILABLE 거래 가능, NEGOTIATING 협의 중, COMPLETED 거래 완료, WITHDRAWN 보류."
                    + " dealType을 함께 보내면 그 거래 유형만 놓고 판단한다.")
        String dealStatus) {
  @Override
  public String toString() {
    return "PropertyListRequest[redacted]";
  }
}
