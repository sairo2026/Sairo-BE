package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public record ExportEventsResponse(List<Item> items) {

  public record Item(
      String action, @Schema(nullable = true) Long actorMembershipId, OffsetDateTime occurredAt) {}
}
