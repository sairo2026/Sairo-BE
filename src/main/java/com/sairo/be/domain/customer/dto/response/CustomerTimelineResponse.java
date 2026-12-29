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
                "CUSTOMER_MERGED"
              })
          String kind,
      OffsetDateTime at,
      Long sourceId,
      @Schema(nullable = true) String title,
      @Schema(nullable = true) String detail,
      @Schema(nullable = true) String fromStatus,
      @Schema(nullable = true) String toStatus,
      @Schema(nullable = true) String actorName,
      @Schema(nullable = true) String subjectName) {}
}
