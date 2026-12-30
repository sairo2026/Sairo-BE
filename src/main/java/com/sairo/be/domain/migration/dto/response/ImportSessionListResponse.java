package com.sairo.be.domain.migration.dto.response;

import java.util.List;

public record ImportSessionListResponse(
    List<ImportSessionResponse> items, int page, int size, boolean hasNext) {}
