package com.sairo.be.domain.office.dto.response;

import com.sairo.be.global.port.CoOwnerAuthority.Permission;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class CoOwnerResponses {

  private CoOwnerResponses() {}

  @Schema(name = "CoOwnerList")
  public record CoOwnerList(
      @Schema(description = "false면 화면을 숨긴다") boolean enabled,
      @Schema(description = "공동 대표를 지정할 수 있는 주 대표인지") boolean canManage,
      @Schema(description = "로그인한 직원이 공동 대표로서 가진 권한") List<Permission> myPermissions,
      List<CoOwnerItem> items) {}

  @Schema(name = "CoOwnerItem")
  public record CoOwnerItem(
      Long membershipId,
      String displayName,
      @Schema(description = "ACTIVE 또는 SUSPENDED") String status,
      List<Permission> permissions,
      OffsetDateTime grantedAt,
      @Schema(nullable = true) OffsetDateTime suspendedAt,
      long version) {}
}
