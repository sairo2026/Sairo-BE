package com.sairo.be.domain.property.dto.request;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;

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
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate moveInBy) {}
