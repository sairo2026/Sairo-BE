package com.sairo.be.domain.property.dto.request;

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
    LocalDate moveInBy) {
  @Override
  public String toString() {
    return "PropertyListRequest[redacted]";
  }
}
