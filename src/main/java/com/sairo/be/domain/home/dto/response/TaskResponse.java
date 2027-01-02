package com.sairo.be.domain.home.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;

@Schema(description = "업무 생성·수정 응답(TaskCreateResponse, TaskUpdateResponse)이다.")
public record TaskResponse(
    Long taskId,
    Long officeId,
    String title,
    Long assigneeMembershipId,
    LocalDate dueDate,
    @Schema(nullable = true, description = "HH:mm") String dueTime,
    @Schema(nullable = true) Long relatedCustomerId,
    @Schema(nullable = true) Long relatedPropertyId,
    @Schema(nullable = true) String memo,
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
    @Schema(nullable = true) Long sourceId,
    @Schema(nullable = true) OffsetDateTime completedAt,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    long version,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(
            nullable = true,
            allowableValues = {"RECONTACT", "SITE_VISIT"},
            description = "재연락 RECONTACT, 임장 SITE_VISIT(기능이 켜진 때만). 정하지 않았으면 없다")
        String taskKind,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(
            allowableValues = {"HIGH", "NORMAL", "LOW"},
            description = "업무의 중요도. 정하지 않았으면 NORMAL. 공유 업무 만들기 응답에는 없다")
        String importance) {

  public TaskResponse withoutImportance() {
    return new TaskResponse(
        taskId,
        officeId,
        title,
        assigneeMembershipId,
        dueDate,
        dueTime,
        relatedCustomerId,
        relatedPropertyId,
        memo,
        status,
        sourceType,
        sourceId,
        completedAt,
        createdAt,
        updatedAt,
        version,
        taskKind,
        null);
  }
}
