package com.sairo.be.domain.visit.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class ConfirmedScheduleResponses {

  private ConfirmedScheduleResponses() {}

  public record PublicConfirmedVisitResponse(
      String state,
      long scheduleVersion,
      String managerDisplayName,
      @Schema(
              allowableValues = {"REPRESENTATIVE_AGENT", "AFFILIATED_AGENT", "ASSISTANT", "STAFF"},
              description =
                  "담당자의 법적 신분 표시. 서버가 확인한 값만 쓴다. REPRESENTATIVE_AGENT는 사무소 대표 계정, AFFILIATED_AGENT는"
                      + " 고용명부에 소속공인중개사로 연결되고 고용 기간 안인 경우, ASSISTANT는 대표가 중개보조원으로 확인해 기록한 경우, 그 밖의"
                      + " 직원(미기록·미확인·중개보조원 아님 포함)은 모두 STAFF다.")
          String managerLegalRole,
      String officeContactPhone,
      List<ConfirmedVisitItem> items) {}

  public record ConfirmedVisitItem(
      int sortOrder,
      OffsetDateTime scheduledStartAt,
      OffsetDateTime scheduledEndAt,
      String propertyAddress,
      @Schema(nullable = true) Integer travelDurationMinutes) {}

  public record ApproverConfirmedScheduleResponse(
      List<ApproverScheduleItem> items, String officeName, String officeContactPhone) {}

  public record ApproverScheduleItem(
      Long scheduleItemId,
      OffsetDateTime scheduledStartAt,
      OffsetDateTime scheduledEndAt,
      String result,
      String state,
      @Schema(nullable = true, deprecated = true, description = "내부 번호라 값을 돌려주지 않으며 항상 null이다")
          Long confirmedRequestId,
      String applicantOfficeName,
      String applicantBrokerName,
      String applicantRelation) {}
}
