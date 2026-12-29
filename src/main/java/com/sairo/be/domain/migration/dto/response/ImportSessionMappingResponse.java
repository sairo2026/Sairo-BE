package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public record ImportSessionMappingResponse(List<Long> applied, List<Skipped> skipped) {

  public record Skipped(
      long batchId,
      @Schema(allowableValues = {"HEADER_MISMATCH", "TYPE_MISMATCH", "NOT_EDITABLE"})
          String reason) {}
}
