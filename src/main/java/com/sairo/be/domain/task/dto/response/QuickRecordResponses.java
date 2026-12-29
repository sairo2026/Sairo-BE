package com.sairo.be.domain.task.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public final class QuickRecordResponses {

  private QuickRecordResponses() {}

  @Schema(description = "사무소가 정한 고객 빠른 저장 수집 안내값. configured가 false면 나머지는 null")
  public record CustomerDefaults(
      boolean configured,
      @Schema(nullable = true) String dataSource,
      @Schema(nullable = true) String processingBasis,
      @Schema(nullable = true) String dataPurpose,
      @Schema(nullable = true) Integer retentionMonths,
      @Schema(nullable = true) OffsetDateTime updatedAt,
      @Schema(nullable = true) Long version) {}

  public record SamePhoneCustomer(Long customerId, String name) {}

  @Schema(description = "고객 빠른 저장 결과. 실제로 저장한 수집 안내값을 함께 돌려준다.")
  public record QuickCustomer(
      Long customerId,
      Long version,
      String name,
      @Schema(nullable = true) String phone,
      OffsetDateTime createdAt,
      String dataSource,
      String processingBasis,
      String dataPurpose,
      LocalDate retentionUntil,
      List<SamePhoneCustomer> samePhoneCustomers,
      @Schema(description = "같은 번호 고객이 5명보다 많으면 true") boolean samePhoneHasMore,
      @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true)
          Boolean otherManagerOverlap,
      @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) String overlapMessage) {}

  public record QuickProperty(
      Long propertyId,
      Long version,
      String name,
      Long categoryId,
      boolean unclassified,
      String registrationStage,
      OffsetDateTime createdAt) {}

  public record PendingItem(
      Long quickRecordId,
      @Schema(allowableValues = {"CUSTOMER", "PROPERTY"}) String targetType,
      Long targetId,
      String name,
      @Schema(description = "고객 NAME, PHONE. 매물 CATEGORY, ADDRESS, ACTIVATION")
          List<String> missing,
      Long createdByMembershipId,
      String createdByName,
      OffsetDateTime createdAt) {}

  public record PendingList(
      List<PendingItem> items, @Schema(nullable = true) String nextCursor, boolean hasNext) {}
}
