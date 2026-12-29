package com.sairo.be.domain.office.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "구성원 한 명의 상세와 인계될 업무 건수")
public record MembershipDetailResponse(
    Long membershipId,
    Long officeId,
    Long userId,
    String displayName,
    String role,
    String roleGroup,
    String status,
    String requestSource,
    String qualificationNumber,
    Boolean employmentReportConfirmed,
    Boolean trainingConfirmed,
    boolean billable,
    OffsetDateTime approvedAt,
    AssignedCounts assignedCounts,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    Long version,
    @Schema(
            nullable = true,
            description =
                "대표가 확인해 기록한 법적 신분. ASSISTANT, NOT_ASSISTANT, UNCONFIRMED 중 하나이고 미기록이면 null")
        String legalIdentity,
    @Schema(nullable = true, description = "법적 신분을 기록한 시각. 미기록이면 null")
        OffsetDateTime legalIdentityConfirmedAt,
    @Schema(description = "승인된 직원의 법적 신분이 미기록이거나 아직 확인하지 못함이면 true. 대표가 확인하도록 안내하는 값이다")
        boolean legalIdentityNeedsConfirmation) {

  public record AssignedCounts(
      long customers,
      long properties,
      long tasks,
      long contracts,
      long confirmedVisits,
      @Schema(description = "직접 만든 미완료 업무 수(자동 업무 제외). 인계 미리보기의 업무와 같은 조건이고 1000건까지만 센다")
          long manualTasks,
      @Schema(description = "직접 만든 미완료 업무가 1000건을 넘어 끊어 셌으면 true") boolean manualTasksCapped) {}
}
