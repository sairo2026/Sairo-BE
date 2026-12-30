package com.sairo.be.domain.auth.dto.request;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.List;

@Schema(
    description = "카카오 로그인수단 연결 요청. code와 state만 보내거나, mergeTicket과 mergeUnusedAccount=true만 보낸다")
public record LinkKakaoRequest(
    @Schema(description = "카카오 인가 코드", nullable = true) @Size(max = 2000) String code,
    @Schema(description = "인가 시작 때 받은 state", nullable = true) @Size(max = 200) String state,
    @Schema(description = "합치기 동의가 필요하다는 409가 준 일회용 값", nullable = true) @Size(max = 2000)
        String mergeTicket,
    @Schema(description = "409가 알려 준 사용하지 않은 계정을 닫고 합치는 데 동의하면 true", nullable = true)
        Boolean mergeUnusedAccount) {

  public boolean merging() {
    List<FieldErrorItem> errors = new ArrayList<>();
    boolean agreed = Boolean.TRUE.equals(mergeUnusedAccount);
    if (mergeTicket == null && !agreed) {
      require("code", code, errors);
      require("state", state, errors);
    } else {
      require("mergeTicket", mergeTicket, errors);
      if (!agreed) {
        errors.add(
            new FieldErrorItem("mergeUnusedAccount", FieldErrorCode.REQUIRED, "합치기 동의가 필요합니다."));
      }
      forbid("code", code, errors);
      forbid("state", state, errors);
    }
    if (!errors.isEmpty()) {
      throw BusinessException.withFieldErrors(ErrorCode.INVALID_REQUEST, errors);
    }
    return agreed;
  }

  private static void require(String field, String value, List<FieldErrorItem> errors) {
    if (value == null || value.isBlank()) {
      errors.add(new FieldErrorItem(field, FieldErrorCode.REQUIRED, "값을 보내야 합니다."));
    }
  }

  private static void forbid(String field, String value, List<FieldErrorItem> errors) {
    if (value != null) {
      errors.add(new FieldErrorItem(field, FieldErrorCode.NOT_ALLOWED, "합치기 요청에는 보낼 수 없습니다."));
    }
  }
}
