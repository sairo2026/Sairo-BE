package com.sairo.be.domain.ops.dto.response;

import com.sairo.be.domain.ops.service.OfficeUsageLevels.Kind;
import com.sairo.be.domain.ops.service.OfficeUsageLevels.Level;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class OpsOfficeUsageResponses {

  private OpsOfficeUsageResponses() {}

  @Schema(description = "사무소 한 곳의 저장 건수와 동시에 쓰는 인원이다.")
  public record OfficeUsageResponse(
      long officeId,
      String officeName,
      @Schema(description = "내부 시험 사무소인지") boolean internalTest,
      @Schema(description = "저장 건수를 센 시각. 아직 세지 않았으면 없다.") OffsetDateTime countedAt,
      @Schema(description = "정한 값에 가깝거나 넘은 항목이 하나라도 있는지") boolean warning,
      List<OfficeUsageItem> items) {}

  @Schema(description = "항목 하나의 사용량이다. 정한 값을 넘어도 기능을 막지 않는다.")
  public record OfficeUsageItem(
      Kind kind,
      @Schema(description = "쓰고 있는 수. 세지 않았으면 없다.") Long used,
      @Schema(description = "보관함에 있는 수. 고객과 매물만 있고 한도와 비교하지 않는다.") Long archived,
      @Schema(description = "정한 값. 정하지 않았으면 없다.") Long limit,
      @Schema(description = "NO_LIMIT 정한 값 없음, NOT_COUNTED 아직 세지 않음, NORMAL 여유, NEAR 가까움, OVER 넘음")
          Level level) {}
}
