package com.sairo.be.domain.migration.dto.response;

import java.util.List;

public record BulkJobListResponse(
    List<BulkJobResponse> items, int page, int size, boolean hasNext) {}
