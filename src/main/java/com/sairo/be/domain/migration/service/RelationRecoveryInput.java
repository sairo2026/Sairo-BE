package com.sairo.be.domain.migration.service;

import static com.sairo.be.domain.migration.service.ImportRequestParser.invalid;
import static com.sairo.be.domain.migration.service.ImportRequestParser.requireObject;
import static com.sairo.be.domain.migration.service.ImportRequestParser.text;

import com.sairo.be.domain.migration.dto.request.RelationRecoveryRequest;
import com.sairo.be.domain.migration.dto.request.RelationRecoveryRequest.Confirmation;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Set;
import tools.jackson.databind.JsonNode;

final class RelationRecoveryInput {
  private static final Set<String> FIELDS =
      Set.of(
          "sourceSystem",
          "relationSourceId",
          "propertySourceId",
          "customerSourceId",
          "role",
          "startDate",
          "endDate");

  private RelationRecoveryInput() {}

  static Confirmation confirmation(JsonNode body) {
    requireObject(body, Set.of("relation", "previewToken", "confirm"));
    JsonNode confirm = body.get("confirm");
    if (confirm == null || !confirm.isBoolean() || !confirm.booleanValue()) {
      throw invalid("confirm", FieldErrorCode.INVALID_VALUE, "대표가 대조한 한 건만 명시적으로 확인해 주세요.");
    }
    String token = text(body, "previewToken", "previewToken", 36);
    if (!token.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
      throw invalid("previewToken", FieldErrorCode.INVALID_FORMAT, "미리보기 번호를 확인해 주세요.");
    }
    return new Confirmation(read(body.get("relation")), token, true);
  }

  static RelationRecoveryRequest read(JsonNode body) {
    requireObject(body, FIELDS);
    String role = text(body, "role", "role", 8);
    if (!role.equals("OWNER") && !role.equals("OCCUPANT")) {
      throw invalid("role", FieldErrorCode.INVALID_VALUE, "소유 또는 점유 역할을 확인해 주세요.");
    }
    LocalDate start = date(body, "startDate");
    LocalDate end =
        body.get("endDate") == null || body.get("endDate").isNull() ? null : date(body, "endDate");
    if (end != null && end.isBefore(start)) throw new BusinessException(ErrorCode.INVALID_RANGE);
    return new RelationRecoveryRequest(
        text(body, "sourceSystem", "sourceSystem", 100),
        key(body, "relationSourceId"),
        key(body, "propertySourceId"),
        key(body, "customerSourceId"),
        role,
        start,
        end);
  }

  private static String key(JsonNode body, String field) {
    String key = text(body, field, field, 200);
    if (key.startsWith(ImportTargetFields.AUTO_SOURCE_ID_PREFIX)
        || key.chars().anyMatch(Character::isISOControl)) {
      throw invalid(field, FieldErrorCode.NOT_ALLOWED, "자동 생성 번호는 사용할 수 없습니다. 원본 번호를 확인해 주세요.");
    }
    return key;
  }

  private static LocalDate date(JsonNode body, String field) {
    String value = text(body, field, field, 10);
    try {
      LocalDate day = LocalDate.parse(value);
      if (day.getYear() > 0) return day;
    } catch (DateTimeParseException ignored) {
      // 잘못된 원문은 오류에 포함하지 않는다.
    }
    throw invalid(field, FieldErrorCode.INVALID_FORMAT, "달력에 있는 날짜를 YYYY-MM-DD 형식으로 입력해 주세요.");
  }
}
