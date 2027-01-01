package com.sairo.be.domain.customer.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public record CustomerTimelineResponse(
    Long customerId,
    List<Item> items,
    @Schema(nullable = true) String nextCursor,
    boolean hasNext) {

  public record Item(
      @Schema(
              allowableValues = {
                "CONSULTATION",
                "VISIT_STATUS",
                "CONTRACT_STATUS",
                "TASK_CREATED",
                "TASK_DONE",
                "ASSIGNMENT",
                "CUSTOMER_CREATED",
                "CUSTOMER_MERGED",
                "VISIT_APPOINTMENT"
              })
          String kind,
      OffsetDateTime at,
      Long sourceId,
      @Schema(nullable = true) String title,
      @Schema(nullable = true) String detail,
      @Schema(description = "detail이 200자에서 잘렸으면 true") boolean detailTruncated,
      @Schema(nullable = true) String fromStatus,
      @Schema(nullable = true) String toStatus,
      @Schema(nullable = true) String actorName,
      @Schema(nullable = true) String subjectName,
      @Schema(
              nullable = true,
              allowableValues = {"RECONTACT", "SITE_VISIT"},
              description = "TASK_CREATED, TASK_DONE에서 업무의 종류. SITE_VISIT은 기능이 켜진 때만")
          String taskKind,
      @Schema(
              nullable = true,
              allowableValues = {"PHONE", "SMS", "MESSENGER", "IN_PERSON"})
          String contactMethod) {}
}
