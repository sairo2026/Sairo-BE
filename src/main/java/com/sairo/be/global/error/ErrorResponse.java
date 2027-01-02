package com.sairo.be.global.error;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;

@Schema(
    description =
        "모든 오류 응답의 공통 형식이다. 상황에 따라 retryAfterSeconds, actionUrl, 로그인 실패 횟수(failedAttempts, remainingAttempts, maxAttempts, lockMinutes) 같은 선택 필드가 더해진다.")
public record ErrorResponse(
    @Schema(description = "오류 코드", example = "RESOURCE_NOT_FOUND") String code,
    @Schema(description = "사용자에게 보여줄 한글 오류 메시지", example = "요청한 리소스를 찾을 수 없습니다.") String message,
    @Schema(description = "오류 추적용 UUID") String traceId,
    @Schema(
            description =
                "같은 요청을 다시 보내도 되는지. true는 잠시 뒤 재시도 가능, false는 요청이나 상태를 고쳐야 함, 필드가 없으면 서버가 판단하지 못한 경우다. 저장 요청은 true여도 Idempotency-Key 없이 자동으로 다시 보내지 말고 결과를 먼저 확인한다.")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Boolean retryable,
    @Schema(description = "필드별 오류 목록. 주로 400 INVALID_REQUEST에 포함되고 고칠 입력이 있는 다른 오류에도 포함될 수 있다")
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        List<FieldErrorItem> fieldErrors,
    @Schema(hidden = true) @JsonAnyGetter Map<String, Object> details) {

  public static ErrorResponse of(ErrorCode errorCode, String message, String traceId) {
    return new ErrorResponse(
        errorCode.name(), message, traceId, errorCode.retryable(), List.of(), Map.of());
  }

  public static ErrorResponse of(BusinessException exception, String traceId) {
    return new ErrorResponse(
        exception.getErrorCode().name(),
        exception.getMessage(),
        traceId,
        exception.getErrorCode().retryable(),
        exception.getFieldErrors(),
        exception.getDetails());
  }
}
