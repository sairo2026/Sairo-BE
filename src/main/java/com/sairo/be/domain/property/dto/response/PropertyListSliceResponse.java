package com.sairo.be.domain.property.dto.response;

import java.util.List;

public record PropertyListSliceResponse(
    List<PropertyListItemResponse> items, int page, int size, boolean hasNext) {}
