package com.sairo.be.domain.visit.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class StaffCoordinationResponses {

  private StaffCoordinationResponses() {}

  public record StaffCoordinationResponse(
      boolean enabled,
      @Schema(nullable = true) StaffAvailability customerAvailability,
      List<Companion> companions,
      List<SkippedCandidate> skippedCandidates,
      List<PhoneConfirmation> phoneConfirmations) {}

  public record StaffAvailability(
      String contactMethod,
      OffsetDateTime heardAt,
      OffsetDateTime recordedAt,
      @Schema(nullable = true) String recordedByName,
      @Schema(description = "false이면 고객이 그 뒤에 링크로 직접 답한 시간을 쓴다.") boolean inUse,
      List<StaffAvailabilitySlot> timeSlots) {}

  public record StaffAvailabilitySlot(OffsetDateTime startsAt, OffsetDateTime endsAt) {}

  public record Companion(Long customerId, String customerName) {}

  public record SkippedCandidate(
      Long candidatePropertyId, String reasonCode, OffsetDateTime skippedAt) {}

  public record PhoneConfirmation(
      Long scheduleItemId,
      Long candidatePropertyId,
      String recordKind,
      String approverConsentMethod,
      OffsetDateTime approverConsentedAt,
      @Schema(nullable = true) String customerConsentMethod,
      @Schema(nullable = true) OffsetDateTime customerConsentedAt,
      boolean outsideApprovedTime,
      @Schema(nullable = true) String recordedByName) {}

  public record StaffCoordinationChangeResponse(Long coordinationId, String status, Long version) {}

  public record PhoneConfirmationResponse(
      Long coordinationId,
      String coordinationStatus,
      Long version,
      Long scheduleItemId,
      Long candidatePropertyId,
      OffsetDateTime startAt,
      OffsetDateTime endAt,
      @Schema(nullable = true) Long replacedScheduleItemId,
      int closedRequestCount) {}
}
