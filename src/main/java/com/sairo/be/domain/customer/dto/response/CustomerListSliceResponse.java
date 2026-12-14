package com.sairo.be.domain.customer.dto.response;

import java.util.List;

public record CustomerListSliceResponse(
    List<CustomerListItemResponse> items, int page, int size, boolean hasNext) {}
