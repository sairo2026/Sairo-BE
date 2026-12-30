package com.sairo.be.domain.migration.dto.response;

import java.util.List;

public record BulkJobPreviewResponse(String kind, int total, int maxItems, List<Reason> breakdown) {

  public record Reason(String reason, long count) {}
}
