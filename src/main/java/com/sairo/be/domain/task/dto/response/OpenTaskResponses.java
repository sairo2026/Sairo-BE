package com.sairo.be.domain.task.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public final class OpenTaskResponses {

  private OpenTaskResponses() {}

  public record OpenTask(
      long taskId,
      String title,
      LocalDate dueDate,
      @Schema(nullable = true, description = "HH:mm") String dueTime,
      @Schema(nullable = true) Long relatedCustomerId,
      @Schema(nullable = true) String relatedCustomerName,
      @Schema(nullable = true) Long relatedPropertyId,
      @Schema(nullable = true) String relatedPropertyName,
      Long openedByMembershipId,
      String openedByName,
      OffsetDateTime openedAt,
      long version) {}

  public record OpenTaskList(
      List<OpenTask> items, @Schema(nullable = true) String nextCursor, boolean hasNext) {}

  @Schema(description = "나눠 맡는 업무의 현재 상태")
  public record OpenTaskState(
      long taskId,
      @Schema(allowableValues = {"OPEN", "CLAIMED", "CLOSED"}) String state,
      Long assigneeMembershipId,
      long version) {}
}
