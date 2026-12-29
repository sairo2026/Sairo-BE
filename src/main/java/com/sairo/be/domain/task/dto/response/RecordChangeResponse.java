package com.sairo.be.domain.task.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public record RecordChangeResponse(
    List<Item> items, @Schema(nullable = true) String nextCursor, boolean hasNext) {

  @Schema(name = "RecordChangeItem")
  public record Item(
      long changeId,
      @Schema(description = "바뀐 항목의 이름. 값은 저장하지 않는다. 모르는 이름이 늘어날 수 있다") List<String> fields,
      Long actorMembershipId,
      String actorName,
      OffsetDateTime at) {}
}
