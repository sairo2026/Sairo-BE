package com.sairo.be.domain.ops.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

public final class OpsFileRetentionResponses {

  private OpsFileRetentionResponses() {}

  @Schema(description = "업로드 파일 보관·삭제 현황이다. 파일 키·이름·내용은 담지 않는다.")
  public record Summary(
      @Schema(description = "자동 삭제 스위치. false이면 대상만 기록하고 지우지 않는다") boolean deleteEnabled,
      @Schema(description = "아직 지우지 않은 보관 대상 수") long pending,
      @Schema(description = "삭제 기한이 지났고 보류가 아닌 대상 수") long overdue,
      @Schema(description = "운영자가 보류한 대상 수") long held,
      @Schema(description = "삭제를 마친 대상 수") long deleted,
      @Schema(description = "가장 오래된 기한 초과 대상의 기한") OffsetDateTime oldestOverdueDueAt) {}

  @Schema(description = "파일 보관 대상 한 건이다.")
  public record Item(
      long id,
      @Schema(description = "REGISTRATION_EVIDENCE 또는 IMPORT_SOURCE_FILE") String targetType,
      @Schema(description = "REGISTRATION_EVIDENCE는 신청 ID, IMPORT_SOURCE_FILE은 이전 ID")
          long targetId,
      Long officeId,
      String ruleCode,
      @Schema(description = "보관 기간을 세기 시작한 시각") OffsetDateTime anchorAt,
      @Schema(description = "삭제 기한") OffsetDateTime dueAt,
      @Schema(description = "PENDING 또는 DELETED") String status,
      int objectCount,
      int attemptCount,
      OffsetDateTime lastAttemptAt,
      @Schema(description = "마지막 실패 사유 분류. 원문 메시지는 담지 않는다") String lastErrorCode,
      OffsetDateTime deletedAt,
      OffsetDateTime holdUntil,
      String holdReason,
      @Schema(description = "보류 상태 비교값. 보류·해제 요청에 그대로 돌려보낸다. 보류 이력이 없으면 0") long holdVersion) {}
}
