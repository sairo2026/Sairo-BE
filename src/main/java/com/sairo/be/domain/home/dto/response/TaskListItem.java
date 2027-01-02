package com.sairo.be.domain.home.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;

@Schema(description = "업무 목록(TaskListResponse)의 항목이다.")
public record TaskListItem(
    Long taskId,
    String title,
    Long assigneeMembershipId,
    String assigneeName,
    LocalDate dueDate,
    @Schema(nullable = true, description = "HH:mm") String dueTime,
    @Schema(nullable = true) Long relatedCustomerId,
    @Schema(nullable = true) String relatedCustomerName,
    @Schema(nullable = true) Long relatedPropertyId,
    @Schema(nullable = true) String relatedPropertyName,
    @Schema(nullable = true) String memo,
    @Schema(nullable = true) OffsetDateTime completedAt,
    @Schema(allowableValues = {"TODO", "DONE", "CANCELLED"}) String status,
    @Schema(
            allowableValues = {
              "MANUAL",
              "VISIT",
              "CONTRACT_BALANCE",
              "CONTRACT_MATURITY",
              "CONTRACT_INTERIM",
              "CONTRACT_MOVE_IN"
            })
        String sourceType,
    @Schema(nullable = true, description = "sourceType이 MANUAL이 아닐 때 원천 데이터 번호") Long sourceId,
    Long officeId,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    long version,
    @Schema(
            allowableValues = {"PERSONAL", "ASSIGNED", "SHARED"},
            description = "공유 업무이면 SHARED, 다른 사람이 배정했으면 ASSIGNED, 그 밖에는 PERSONAL")
        String scope,
    boolean shared,
    @Schema(description = "공유 업무를 누군가 맡았는지. 공유 업무가 아니면 false") boolean claimed,
    @Schema(nullable = true, description = "현재 담당자를 정한 배정자") Long assignedByMembershipId,
    @Schema(nullable = true) String assignedByName,
    @Schema(nullable = true) OffsetDateTime assignedAt,
    @Schema(nullable = true, description = "일괄 인계 전 원래 소유자. 현재 담당자와 같으면 null")
        Long originMembershipId,
    @Schema(nullable = true) String originName,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(
            nullable = true,
            allowableValues = {"RECONTACT", "SITE_VISIT"},
            description = "재연락 RECONTACT, 임장 SITE_VISIT(기능이 켜진 때만). 정하지 않았으면 없다")
        String taskKind,
    @Schema(
            allowableValues = {"HIGH", "NORMAL", "LOW"},
            description = "업무의 중요도. 정하지 않았으면 NORMAL")
        String importance,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(nullable = true, description = "여럿에게 올린 업무의 상태. 올리지 않은 업무에는 없다")
        OpenTask openTask) {

  @Schema(name = "TaskOpenState")
  public record OpenTask(
      @Schema(allowableValues = {"WAITING", "CLAIMED"}) String state,
      Long openedByMembershipId,
      String openedByName,
      @Schema(nullable = true) Long claimedByMembershipId,
      @Schema(nullable = true) String claimedByName) {}
}
