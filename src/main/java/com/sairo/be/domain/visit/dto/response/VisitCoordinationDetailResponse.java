package com.sairo.be.domain.visit.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public record VisitCoordinationDetailResponse(
    Long coordinationId,
    String status,
    @Schema(nullable = true) Long customerId,
    String customerName,
    Long managerMembershipId,
    String managerName,
    @Schema(nullable = true) Long confirmedScheduleVersion,
    @Schema(nullable = true) CustomerLink customerLink,
    @Schema(nullable = true) RescheduleAlert rescheduleAlert,
    LocalDate periodStartDate,
    LocalDate periodEndDate,
    @Schema(nullable = true) OffsetDateTime customerRespondedAt,
    List<TimeSlot> customerTimeSlots,
    List<Candidate> candidateProperties,
    List<ScheduleItem> scheduleItems,
    List<Alternative> alternatives,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    Long version,
    Long officeId,
    @Schema(nullable = true, description = "직원이 직접 기록한 방문이 아니면 null이다.")
        DirectVisitRecordResponses.DirectRecord directRecord) {

  public record CustomerLink(
      Long linkId,
      OffsetDateTime issuedAt,
      OffsetDateTime expiresAt,
      @Schema(nullable = true) OffsetDateTime revokedAt,
      int responseVersion) {}

  public record RescheduleAlert(
      String triggerType,
      @Schema(nullable = true) String reason,
      OffsetDateTime raisedAt,
      @Schema(nullable = true) Long approvalId) {}

  public record TimeSlot(OffsetDateTime startsAt, OffsetDateTime endsAt) {}

  public record Candidate(
      Long candidatePropertyId,
      Long propertyId,
      int sortOrder,
      String propertyName,
      @Schema(nullable = true) String propertyAddress,
      Long ownerOfficeId,
      String ownerOfficeName,
      boolean crossOffice,
      @Schema(nullable = true) Long grantId,
      @Schema(nullable = true) String grantState,
      @Schema(nullable = true) String propertyAddressDetail,
      @Schema(nullable = true) OffsetDateTime approverRespondedAt,
      List<TimeSlot> approverTimeSlots,
      List<TimeSlot> applicableSlots,
      int visitDurationMinutes,
      int travelDurationMinutes,
      @Schema(nullable = true) Long approvalId,
      @Schema(
              nullable = true,
              description = "일정 구성을 저장할 때 계산한 이 매물의 방문 시작 시각이다. 저장한 적이 없거나 순서 목록에서 빠졌으면 null이다.")
          OffsetDateTime suggestedStartAt,
      @Schema(description = "계약 체결 등으로 진행 중인 거래 제안이 없는 매물이다. 새 방문 후보로 담을 수 없고 고객 링크에도 나타나지 않는다.")
          boolean listingClosed,
      @Schema(description = "이번 조율에서 건너뛴 매물이다. 일정 구성·신청·고객 링크에서 빠진다.") boolean skipped) {}

  public record ScheduleItem(
      Long itemId,
      Long candidatePropertyId,
      @Schema(nullable = true) OffsetDateTime scheduledStartAt,
      @Schema(nullable = true) OffsetDateTime scheduledEndAt,
      String result,
      @Schema(nullable = true) OffsetDateTime resultRecordedAt,
      int correctionCount,
      String state,
      @Schema(nullable = true) Boolean travelFeasibleToNext) {}

  public record Alternative(
      Long scheduleItemId,
      Long candidatePropertyId,
      OffsetDateTime startAt,
      OffsetDateTime endAt,
      Checks checks) {}

  public record Checks(
      String customer,
      String broker,
      String approverCondition,
      String confirmedVisits,
      String travel) {}
}
