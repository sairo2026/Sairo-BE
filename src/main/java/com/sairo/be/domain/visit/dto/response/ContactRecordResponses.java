package com.sairo.be.domain.visit.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class ContactRecordResponses {

  private ContactRecordResponses() {}

  @Schema(description = "긴급·현장 방문·전화 합의 방문 연락 기록")
  public record ContactRecordResponse(
      Long id,
      Long coordinationId,
      Long propertyId,
      String recordKind,
      String contactParty,
      String contactMethod,
      OffsetDateTime visitStartsAt,
      boolean outsideApprovedTime,
      String approverConsentMethod,
      OffsetDateTime approverConsentedAt,
      String memo,
      Long recordedByMembershipId,
      OffsetDateTime recordedAt,
      @Schema(description = "기록한 구성원의 표시 이름. 조회할 수 없으면 null", nullable = true)
          String recordedByName) {}

  public record ContactRecordListResponse(List<ContactRecordResponse> items) {}
}
