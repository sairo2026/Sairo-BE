package com.sairo.be.domain.task.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public final class HandoverResponses {

  private HandoverResponses() {}

  public record KindCount(String targetType, int count, boolean capped) {}

  @Schema(description = "넘기기 전에 보는 종류별 건수. 1,000건을 넘으면 capped가 true다.")
  public record HandoverPreview(Long fromMembershipId, String fromName, List<KindCount> kinds) {}

  public record HandoverItem(
      String targetType, long targetId, @Schema(nullable = true) String title, long version) {}

  public record HandoverItems(
      List<HandoverItem> items, @Schema(nullable = true) String nextCursor, boolean hasNext) {}

  public record MoveResult(
      String targetType,
      long targetId,
      @Schema(
              allowableValues = {
                "MOVED",
                "MOVED_NEEDS_RESCHEDULE",
                "ALREADY_ASSIGNED",
                "ASSIGNEE_CHANGED",
                "VERSION_CONFLICT",
                "CLOSED",
                "NOT_TRANSFERABLE",
                "NOT_RETURNABLE",
                "NOT_FOUND"
              })
          String result,
      @Schema(nullable = true) Long version,
      @Schema(nullable = true) String title) {

    public MoveResult withTitle(String value) {
      return new MoveResult(targetType, targetId, result, version, value);
    }
  }

  @Schema(description = "항목별 이관 결과. 실패한 항목이 있어도 나머지는 저장된다.")
  public record TransferResult(
      int moved, int failed, @Schema(nullable = true) Long delegationId, List<MoveResult> items) {}

  @Schema(description = "휴가 위임을 돌려준 결과. remaining이 0이 될 때까지 다시 부른다.")
  public record ReturnResult(
      int moved, int failed, int remaining, String status, List<MoveResult> items) {}

  public record Delegation(
      long delegationId,
      Long fromMembershipId,
      String fromName,
      Long toMembershipId,
      String toName,
      LocalDate returnOn,
      @Schema(description = "돌려줄 날이 됐는데 아직 끝나지 않았는지") boolean due,
      @Schema(
              allowableValues = {"ACTIVE", "RETURNED", "CANCELLED"},
              description = "CANCELLED는 돌려받지 않고 끝낸 위임이다. 업무는 지금 담당자에게 남는다")
          String status,
      int total,
      int remaining,
      int returned,
      @Schema(
              nullable = true,
              allowableValues = {"MEMBER_UNAVAILABLE", "VISITS_LEFT", "FAILED"},
              description =
                  "저절로 돌려주기를 멈춘 이유. MEMBER_UNAVAILABLE은 돌려받을 구성원의 소속이나 권한이 바뀐 경우,"
                      + " VISITS_LEFT는 대표가 확인할 방문만 남은 경우다")
          String stopReason,
      OffsetDateTime createdAt,
      @Schema(nullable = true) OffsetDateTime closedAt) {}

  public record Delegations(
      List<Delegation> items, @Schema(nullable = true) String nextCursor, boolean hasNext) {}

  public record HistoryItem(
      long id,
      @Schema(allowableValues = {"ASSIGN", "HANDOVER", "RECALL", "CLAIM", "SHARE", "UNSHARE"})
          String action,
      @Schema(nullable = true) Long fromMembershipId,
      @Schema(nullable = true) String fromName,
      Long toMembershipId,
      String toName,
      Long actorMembershipId,
      String actorName,
      OffsetDateTime at) {}

  public record History(
      List<HistoryItem> items, @Schema(nullable = true) String nextCursor, boolean hasNext) {}
}
