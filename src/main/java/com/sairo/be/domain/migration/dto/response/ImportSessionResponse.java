package com.sairo.be.domain.migration.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

@Schema(description = "가져오기 묶음. files와 uploads는 하나를 조회할 때만 온다.")
public record ImportSessionResponse(
    long sessionId,
    @Schema(nullable = true) String name,
    @Schema(allowableValues = {"IDLE", "RUNNING"}) String status,
    @Schema(
            nullable = true,
            allowableValues = {"EXECUTE", "RETRY"})
        String runMode,
    @Schema(description = "실행할 때마다 1씩 커지는 번호. 아직 실행하지 않았으면 0이다. 멈출 때 그대로 보낸다.") long runGeneration,
    @Schema(
            nullable = true,
            allowableValues = {
              "PERMISSION_REVOKED",
              "FILE_DELETED",
              "FILE_CHANGED",
              "CANNOT_START",
              "STOPPED",
              "INTERRUPTED",
              "MANAGED_BY_SUPPORT",
              "EARLIER_FILES_UNFINISHED",
              "OFFICE_WRITE_RESTRICTED",
              "SUBPROCESSING_CONSENT_REQUIRED"
            })
        String stoppedReason,
    @Schema(nullable = true, description = "멈춘 파일. 파일과 상관없이 멈췄으면 null") Long stoppedBatchId,
    @Schema(description = "지금 조회한 사람이 이 묶음에 파일을 더 올릴 수 있으면 true") boolean canAddFiles,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    Summary summary,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) List<File> files,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(nullable = true, description = "큰 파일 올리기. 최근 20건")
        List<ImportUploadResponse> uploads,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(
            nullable = true,
            description = "지금 조회한 사람이 도는 중인 실행에 파일을 더 붙일 수 있으면 true. 지원하지 않는 서버는 보내지 않는다")
        Boolean canAddToRun,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(nullable = true, description = "이번 실행에서 시작하지 못해 건너뛴 파일. 지원하지 않는 서버는 보내지 않는다")
        List<SkippedFile> skippedFiles,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(
            nullable = true,
            description =
                "계약 파일이 끝나기를 기다리는 고객·매물 파일. 기다리는 중이 아니면 비어 있다. 하나를 조회할 때만 오고"
                    + " 지원하지 않는 서버는 보내지 않는다")
        List<WaitingFile> waitingFiles,
    @Schema(description = "한 묶음에 넣고 한 번에 실행할 수 있는 파일 수") int sessionMaxFiles,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(
            nullable = true,
            description =
                "files는 번호순으로 200개까지 온다. 더 있으면 이 값을 fileAfter로 보내 다음 파일을 읽는다."
                    + " 더 없으면 필드가 없다. summary는 늘 묶음 전체의 합계다")
        Long nextFileAfter) {

  @Schema(name = "ImportSessionWaitingFile", description = "batchId와 uploadId 가운데 하나만 온다.")
  public record WaitingFile(
      @Schema(nullable = true) Long batchId,
      @Schema(nullable = true) Long uploadId,
      @Schema(allowableValues = {"NOT_STARTED", "UPLOADING", "SPLITTING", "UPLOAD_FAILED"})
          String reason) {}

  @Schema(name = "ImportSessionSkippedFile")
  public record SkippedFile(
      long batchId,
      @Schema(
              allowableValues = {
                "FILE_CHANGED",
                "FILE_DELETED",
                "MANAGED_BY_SUPPORT",
                "CANNOT_START"
              })
          String reason) {}

  @Schema(description = "줄 수는 끝난 파일 기준이다.")
  public record Summary(
      int files,
      int waitingMapping,
      int ready,
      int executing,
      int completed,
      int failed,
      int cancelled,
      long rows,
      long succeededRows,
      long failedRows,
      long skippedRows) {}

  public record File(
      @Schema(nullable = true, description = "열 연결 전이면 null") String sourceSystem,
      @Schema(nullable = true) String selectedSheetName,
      ImportBatchListResponse.Item batch) {}
}
