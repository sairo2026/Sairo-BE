package com.sairo.be.domain.home.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;
import tools.jackson.databind.JsonNode;

public final class ViewPreferenceResponses {

  private ViewPreferenceResponses() {}

  public record ViewPreferenceList(List<Entry> items) {}

  public record Entry(String key, Long version, OffsetDateTime updatedAt) {}

  @Schema(description = "저장한 적이 없으면 value는 null이고 version은 0이다.")
  public record ViewPreference(
      String key,
      @Schema(type = "object", nullable = true) JsonNode value,
      Long version,
      @Schema(nullable = true) OffsetDateTime updatedAt) {}
}
