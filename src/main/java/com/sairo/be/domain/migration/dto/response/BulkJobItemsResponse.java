package com.sairo.be.domain.migration.dto.response;

import java.util.List;

public record BulkJobItemsResponse(List<Item> items, String nextCursor) {

  public record Item(
      int itemNo,
      String targetType,
      long targetId,
      String name,
      String result,
      String reason,
      long version) {}
}
