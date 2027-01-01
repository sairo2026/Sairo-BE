package com.sairo.be.domain.office.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class OfficeInvitationResponses {

  private OfficeInvitationResponses() {}

  @Schema(name = "OfficeInvitationList")
  public record OfficeInvitationList(
      List<OfficeInvitationItem> items,
      @Schema(description = "다음 장을 읽을 때 before로 그대로 보낸다. 없으면 null", nullable = true)
          String nextBefore) {}

  @Schema(name = "OfficeInvitationItem")
  public record OfficeInvitationItem(
      Long invitationId,
      @Schema(description = "대표가 적은 주소") String email,
      String role,
      String roleGroup,
      @Schema(description = "SENT, ACCEPTED, CANCELLED, EXPIRED. 상대의 가입 여부는 드러내지 않는다")
          String status,
      OffsetDateTime requestedAt,
      OffsetDateTime expiresAt) {}
}
