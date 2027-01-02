package com.sairo.be.domain.legal.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "삭제를 누르면 일어날 일")
public record DeletionEffectResponse(
    @Schema(description = "DELETE, ARCHIVE, BLOCKED, ALREADY_ARCHIVED 중 하나") Effect effect,
    long version,
    @Schema(description = "보관 목록에서 지금 복원할 수 있으면 true") boolean restorable,
    String message,
    @Schema(description = "먼저 정리해야 하는 연결") List<Link> blockedBy,
    @Schema(description = "남아 있는 연결") List<Link> links) {

  public enum Effect {
    DELETE,
    ARCHIVE,
    BLOCKED,
    ALREADY_ARCHIVED
  }

  @Schema(name = "DeletionEffectLink")
  public record Link(
      String type,
      String label,
      @Schema(description = "100까지만 센다") int count,
      @Schema(description = "100건을 넘으면 true") boolean more) {}
}
