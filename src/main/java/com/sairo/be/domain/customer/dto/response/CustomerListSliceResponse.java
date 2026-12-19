package com.sairo.be.domain.customer.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public record CustomerListSliceResponse(
    List<CustomerListItemResponse> items,
    int page,
    int size,
    boolean hasNext,
    @Schema(description = "다음 쪽을 이 위치에서 이어 읽는 표지. 다음 쪽이 없으면 null") String nextCursor,
    @Schema(description = "이전 쪽을 이 위치에서 거슬러 읽는 표지. 이전 쪽이 없으면 null") String prevCursor,
    @Schema(description = "이전 쪽이 있는지 여부") boolean hasPrevious) {}
