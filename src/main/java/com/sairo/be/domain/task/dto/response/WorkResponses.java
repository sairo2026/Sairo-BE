package com.sairo.be.domain.task.dto.response;

import com.sairo.be.domain.home.dto.response.TaskResponse;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class WorkResponses {

  private WorkResponses() {}

  @Schema(description = "일괄 재배정·회수·맡기 한 건의 결과")
  public record ChangeItem(
      String targetType,
      long targetId,
      @Schema(nullable = true) Long previousMembershipId,
      Long assigneeMembershipId,
      long version,
      boolean changed) {}

  @Schema(description = "일괄 재배정을 막은 항목. code는 그 항목만 보냈을 때의 오류 코드다")
  public record ConflictItem(String targetType, long targetId, String code) {}

  @Schema(description = "일괄 재배정·회수·맡기 결과. 하나라도 실패하면 아무것도 바뀌지 않는다.")
  public record ChangeResult(int changed, int unchanged, List<ChangeItem> items) {}

  public record SharedMember(Long membershipId, String name, boolean canEdit) {}

  @Schema(description = "공동 담당 대상 설정 결과")
  public record SharesResult(
      String targetType,
      long targetId,
      List<SharedMember> members,
      List<Long> addedMembershipIds,
      List<Long> removedMembershipIds,
      @Schema(description = "수정까지 허락한 공동 담당자") List<Long> editableMembershipIds) {}

  @Schema(description = "공유 업무 생성 결과")
  public record SharedTaskResult(TaskResponse task, List<Long> participantMembershipIds) {}

  @Schema(description = "배정자·원본 소유자·공동 담당 조회 한 건")
  public record LookupItem(
      String targetType,
      long targetId,
      @Schema(nullable = true) Long assigneeMembershipId,
      @Schema(nullable = true) String assigneeName,
      @Schema(
              nullable = true,
              description = "현재 담당자를 정한 배정자. 배정 이력이 없거나 그 뒤 담당자가 다른 경로로 바뀌었으면 null")
          Long assignedByMembershipId,
      @Schema(nullable = true) String assignedByName,
      @Schema(nullable = true) OffsetDateTime assignedAt,
      @Schema(
              nullable = true,
              allowableValues = {"ASSIGN", "HANDOVER", "RECALL", "CLAIM"})
          String action,
      @Schema(nullable = true, description = "일괄 인계 전 원래 소유자. 현재 담당자와 같으면 null")
          Long originMembershipId,
      @Schema(nullable = true) String originName,
      boolean shared,
      List<SharedMember> sharedMembers) {}

  public record LookupResult(List<LookupItem> items) {}

  public record EditItem(
      long version, long actorMembershipId, OffsetDateTime editedAt, List<String> changedFields) {}

  public record CustomerBrief(
      Long customerId,
      String name,
      Long managingMembershipId,
      String managingName,
      long version,
      OffsetDateTime updatedAt) {}
}
