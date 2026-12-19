package com.sairo.be.global.countjob;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "정확한 건수 계산 작업의 상태다.")
public record CountJobView(
    @Schema(description = "작업 식별자") String jobId,
    @Schema(description = "RUNNING, SUCCEEDED, FAILED, CANCELED, EXPIRED 중 하나")
        CountJobStatus status,
    @Schema(description = "정확한 일치 건수. SUCCEEDED에서만 있다") Long totalElements,
    @Schema(description = "건수를 센 시각. SUCCEEDED에서만 있다") OffsetDateTime countedAt,
    @Schema(description = "작업을 시작한 뒤 흐른 시간(밀리초). 끝난 작업은 걸린 시간") long elapsedMs,
    @Schema(description = "RUNNING일 때 다시 조회할 때까지 기다릴 시간(밀리초)") Integer pollAfterMs,
    @Schema(description = "같은 조건의 기존 작업이나 최근 결과를 돌려준 경우 true") boolean deduplicated,
    @Schema(description = "FAILED일 때 사유(COUNT_TIMEOUT, COUNT_FAILED, INTERRUPTED)")
        String errorCode) {}
