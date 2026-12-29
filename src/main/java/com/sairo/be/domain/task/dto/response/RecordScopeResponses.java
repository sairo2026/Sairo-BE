package com.sairo.be.domain.task.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class RecordScopeResponses {

  private RecordScopeResponses() {}

  @Schema(name = "RecordScopeSetting", description = "직원이 볼 수 있는 기록의 범위")
  public record Setting(
      @Schema(
              allowableValues = {"ALL", "ASSIGNED_AND_SHARED"},
              description = "직원별 값이 없는 직원에게 적용하는 사무소 기본 범위")
          String staffScope,
      List<Member> members,
      @Schema(description = "저장할 때 If-Match로 보낸다") long version,
      @Schema(nullable = true) Long changedByMembershipId,
      @Schema(nullable = true) String changedByName,
      @Schema(nullable = true) OffsetDateTime changedAt) {}

  @Schema(name = "RecordScopeMember")
  public record Member(
      Long membershipId,
      String name,
      @Schema(
              nullable = true,
              allowableValues = {"ALL", "ASSIGNED_AND_SHARED"},
              description = "이 직원에게 따로 정한 범위. null이면 사무소 기본 범위를 따른다")
          String staffScope,
      @Schema(
              allowableValues = {"ALL", "ASSIGNED_AND_SHARED"},
              description = "지금 적용되는 범위")
          String effectiveScope) {}

  @Schema(name = "RecordScopePreview", description = "저장하기 전에 직원별로 보이지 않게 되는 건수")
  public record Preview(List<MemberPreview> items) {}

  @Schema(name = "RecordScopeMemberPreview")
  public record MemberPreview(
      Long membershipId,
      @Schema(allowableValues = {"ALL", "ASSIGNED_AND_SHARED"}) String currentScope,
      @Schema(allowableValues = {"ALL", "ASSIGNED_AND_SHARED"}) String nextScope,
      @JsonInclude(JsonInclude.Include.ALWAYS)
          @Schema(nullable = true, description = "새로 보이지 않게 되는 기록. 범위가 좁아지지 않는 직원은 null")
          Hidden hidden) {}

  @Schema(name = "RecordScopeHiddenCounts")
  public record Hidden(
      HiddenCount customers,
      HiddenCount properties,
      @Schema(description = "진행 중인 계약") HiddenCount contracts,
      @Schema(description = "끝나지 않은 업무") HiddenCount tasks,
      @Schema(description = "끝나지 않은 방문 조율") HiddenCount visits) {}

  @Schema(name = "RecordScopeHiddenCount")
  public record HiddenCount(int count, @Schema(description = "true면 count건 이상") boolean orMore) {}
}
