package com.sairo.be.domain.migration.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "저장했지만 사람이 확인해야 하는 줄이 있는 파일. 처리 중이거나 되돌린 파일은 빠진다.")
public record ImportSessionNeedsCheckResponse(
    List<File> files,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(
            nullable = true,
            description = "이 값을 fileAfter로 보내 다음 파일을 읽는다. files가 비어 있어도 올 수 있다. 더 없으면 필드가 없다")
        Long nextFileAfter) {

  @Schema(name = "ImportSessionNeedsCheckFile")
  public record File(
      long batchId,
      @Schema(description = "담당자를 정하지 못한 매물 줄") long managerUnresolved,
      @Schema(description = "거래 조건을 비운 매물 줄") long dealNotSaved,
      @Schema(description = "계약은 저장했지만 고객 연결이 필요한 줄") long customerLinkRequired,
      @Schema(description = "당사자 이름만 저장한 계약 줄") long customerNameOnly) {}
}
