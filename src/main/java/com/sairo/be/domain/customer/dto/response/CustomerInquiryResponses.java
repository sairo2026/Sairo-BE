package com.sairo.be.domain.customer.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class CustomerInquiryResponses {

  private CustomerInquiryResponses() {}

  @Schema(name = "CustomerInquiry", description = "고객의 문의 한 건과 진행 상태")
  public record Inquiry(
      long inquiryId,
      @Schema(allowableValues = {"DEMAND", "OWNER", "OCCUPANT"}) String role,
      @Schema(nullable = true) String title,
      @Schema(nullable = true) Long demandConditionId,
      @Schema(
              nullable = true,
              allowableValues = {"SALE", "JEONSE", "MONTHLY"})
          String dealType,
      @Schema(nullable = true) Long propertyId,
      @Schema(nullable = true) String propertyName,
      @Schema(
              allowableValues = {
                "INQUIRY",
                "CONTACTED",
                "RECOMMENDED",
                "VISITED",
                "CONTRACTED",
                "ON_HOLD",
                "FAILED"
              })
          String status,
      @Schema(nullable = true) String statusNote,
      @Schema(
              nullable = true,
              allowableValues = {
                "CONTACT_FIRST",
                "OCCUPANT_PRESENT",
                "STAFF_ACCOMPANIED",
                "ANYTIME"
              },
              description = "이 문의의 매물에 방문하는 방법. 정하지 않았으면 null")
          String visitMethod,
      OffsetDateTime statusChangedAt,
      OffsetDateTime createdAt,
      OffsetDateTime updatedAt,
      long version) {}

  @Schema(name = "CustomerInquiryList")
  public record Inquiries(
      Long customerId,
      List<Inquiry> items,
      boolean hasMore,
      @Schema(nullable = true, description = "hasMore가 true일 때 다음 요청의 cursor") String nextCursor) {}

  @Schema(name = "CustomerInquiryStatusChange")
  public record StatusChange(
      String fromStatus,
      String toStatus,
      Long changedByMembershipId,
      String changedByName,
      OffsetDateTime at) {}

  @Schema(name = "CustomerInquiryHistory")
  public record InquiryHistory(List<StatusChange> items, boolean hasMore) {}

  @Schema(name = "CustomerContactWindow")
  public record ContactWindow(
      @Schema(allowableValues = {"MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"}) String day,
      @Schema(description = "HH:mm") String from,
      @Schema(description = "HH:mm. 자정은 24:00") String to) {}

  @Schema(name = "CustomerMergedContactHours", description = "합쳐진 고객에게 따로 저장돼 있던 연락 가능 시간")
  public record MergedContactHours(
      long customerId,
      List<ContactWindow> windows,
      @Schema(nullable = true) String note,
      OffsetDateTime updatedAt) {}

  @Schema(name = "CustomerContactHours", description = "연락 가능 시간. 안내용이며 연락을 막지 않는다.")
  public record ContactHours(
      Long customerId,
      List<ContactWindow> windows,
      @Schema(nullable = true) String note,
      @Schema(nullable = true) OffsetDateTime updatedAt,
      long version,
      @Schema(
              nullable = true,
              description = "남은 고객이 저장한 값이 없어 합쳐진 고객의 값을 보일 때 그 고객. 이때 version은 0이다")
          Long sourceCustomerId,
      @Schema(description = "보이는 값과 별개로 합쳐진 고객들에게 저장돼 있던 값. 최근 20건")
          List<MergedContactHours> mergedHours,
      @Schema(description = "mergedHours에 담지 못한 값이 더 있는지") boolean mergedHoursHasMore) {}
}
