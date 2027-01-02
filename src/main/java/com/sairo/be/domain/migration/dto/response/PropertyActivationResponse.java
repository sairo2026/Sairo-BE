package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public record PropertyActivationResponse(
    long activationId,
    @Schema(description = "ACTIVATE, UNDO") String kind,
    @Schema(description = "WAITING, RUNNING, COMPLETED, STOPPED, CANCELLED") String status,
    @Schema(nullable = true) String stopReason,
    String scope,
    @Schema(nullable = true) Long sessionId,
    @Schema(nullable = true) Long batchId,
    @Schema(nullable = true) Long sourceActivationId,
    @Schema(nullable = true) Long managingMembershipId,
    @Schema(nullable = true) Long unresolvedManagerMembershipId,
    boolean afterImport,
    long files,
    long finishedFiles,
    long waitingFiles,
    @Schema(description = "작업이 끝난 뒤 묶음에 더해져 이 작업이 다루지 않은 매물 파일 수") long addedFiles,
    @Schema(nullable = true, description = "아직 세지 못했으면 null") Long total,
    long processed,
    @Schema(nullable = true) Long remaining,
    long succeeded,
    long unchanged,
    long failed,
    List<Reason> reasons,
    boolean cancellable,
    boolean undoable,
    boolean alreadyRunning,
    long createdByMembershipId,
    OffsetDateTime createdAt,
    @Schema(nullable = true) OffsetDateTime startedAt,
    @Schema(nullable = true) OffsetDateTime finishedAt,
    @Schema(nullable = true, description = "가져오기가 시작되기를 기다리는 기한") OffsetDateTime waitingUntil) {

  @Schema(name = "PropertyActivationReason")
  public record Reason(String reason, long count) {}

  public PropertyActivationResponse asAlreadyRunning() {
    return new PropertyActivationResponse(
        activationId,
        kind,
        status,
        stopReason,
        scope,
        sessionId,
        batchId,
        sourceActivationId,
        managingMembershipId,
        unresolvedManagerMembershipId,
        afterImport,
        files,
        finishedFiles,
        waitingFiles,
        addedFiles,
        total,
        processed,
        remaining,
        succeeded,
        unchanged,
        failed,
        reasons,
        cancellable,
        undoable,
        true,
        createdByMembershipId,
        createdAt,
        startedAt,
        finishedAt,
        waitingUntil);
  }
}
