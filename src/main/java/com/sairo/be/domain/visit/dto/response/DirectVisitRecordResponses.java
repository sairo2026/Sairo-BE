package com.sairo.be.domain.visit.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class DirectVisitRecordResponses {

  private DirectVisitRecordResponses() {}

  @Schema(description = "조율 없이 직원이 직접 기록한 방문의 근거")
  public record DirectRecord(
      String recordedByName,
      OffsetDateTime recordedAt,
      @Schema(description = "항상 false다. 승인자 승인은 이 기록으로 확인되지 않는다.") boolean approverApprovalRecorded,
      @Schema(description = "항상 false다. 고객 동의는 이 기록으로 확인되지 않는다.") boolean customerConsentRecorded,
      List<RecordedCustomer> customers) {}

  public record RecordedCustomer(Long customerId, String customerName, boolean representative) {}

  public record RecordedVisit(
      Long scheduleItemId,
      Long candidatePropertyId,
      Long propertyId,
      OffsetDateTime visitedAt,
      OffsetDateTime endedAt) {}

  public record VisitOverlap(
      @Schema(description = "MANAGER, CUSTOMER, PROPERTY 중 겹친 대상") List<String> kinds,
      @Schema(nullable = true) Long propertyId,
      OffsetDateTime startAt,
      OffsetDateTime endAt,
      @Schema(nullable = true) Long coordinationId,
      @Schema(nullable = true) Long scheduleItemId) {}

  public record DirectVisitRecordResponse(
      Long coordinationId,
      String status,
      @Schema(nullable = true) Long customerId,
      Long managerMembershipId,
      List<RecordedVisit> visits,
      DirectRecord directRecord,
      List<VisitOverlap> overlaps,
      Long version) {}

  public record DirectVisitCustomersResponse(
      Long coordinationId, Long version, DirectRecord directRecord, List<VisitOverlap> overlaps) {}
}
