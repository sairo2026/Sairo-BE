package com.sairo.be.domain.home.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public record TaskSliceResponse(
    List<TaskListItem> items, @Schema(nullable = true) String nextCursor, boolean hasNext) {}
