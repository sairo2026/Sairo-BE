package com.sairo.be.domain.migration.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public final class ImportSessionRequests {

  private ImportSessionRequests() {}

  public record Create(String name) {}

  public record Mapping(Long batchId) {}

  @Schema(name = "ImportSessionRunFile", description = "사용자가 화면에서 확인한 파일과 그때의 버전")
  public record File(Long batchId, Long version) {}

  @Schema(name = "ImportSessionExecute")
  public record Execute(
      Long managingMembershipId, @Schema(description = "실행할 파일. 1개 이상") List<File> files) {}

  @Schema(name = "ImportSessionAddToRun")
  public record AddToRun(
      @Schema(description = "화면에서 본 묶음의 runGeneration. 그 뒤에 새로 시작한 실행에는 붙이지 않고 409로 답한다.")
          Long runGeneration,
      @Schema(description = "지금 실행의 뒤에 붙일 파일. 1개 이상") List<File> files) {}

  @Schema(name = "ImportSessionStop")
  public record Stop(
      @Schema(
              nullable = true,
              description = "화면에서 본 묶음의 runGeneration. 그 뒤에 새로 시작한 실행은 멈추지 않고 409로 답한다.")
          Long runGeneration) {}

  @Schema(name = "ImportSessionRetry")
  public record Retry(@Schema(description = "다시 처리할 파일. 1개 이상") List<File> files) {}
}
