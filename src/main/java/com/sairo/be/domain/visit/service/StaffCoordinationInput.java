package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.global.error.FieldErrorCode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

final class StaffCoordinationInput {

  static final Set<String> METHODS = Set.of("PHONE", "IN_PERSON", "MESSAGE");
  private static final int MEMO_MAX = 300;
  private static final Pattern PHONE_LIKE =
      Pattern.compile("(?<!\\d)(\\+?82[-. ]?)?0?\\d{1,2}[-. ]?\\d{3,4}[-. ]?\\d{4}(?!\\d)");

  private StaffCoordinationInput() {}

  static String choice(JsonNode body, String key, Set<String> allowed) {
    if (CustomerInput.isNull(body, key)) {
      throw CustomerInput.invalid(key, FieldErrorCode.REQUIRED, "필수 입력입니다.");
    }
    JsonNode node = body.get(key);
    if (!node.isString() || !allowed.contains(node.asString())) {
      throw CustomerInput.invalid(key, FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    }
    return node.asString();
  }

  static Instant gridInstant(JsonNode body, String key, String field) {
    OffsetDateTime value = CustomerInput.requiredDateTime(body, key);
    if (value.getSecond() != 0 || value.getNano() != 0 || value.getMinute() % 5 != 0) {
      throw CustomerInput.invalid(field, FieldErrorCode.INVALID_VALUE, "5분 단위여야 합니다.");
    }
    return value.toInstant();
  }

  static String memo(JsonNode body, String key) {
    String memo = CustomerInput.optionalText(body, key, MEMO_MAX, false);
    if (memo != null && PHONE_LIKE.matcher(memo).find()) {
      throw CustomerInput.invalid(key, FieldErrorCode.INVALID_VALUE, "전화번호 같은 개인정보는 메모에 적지 않습니다.");
    }
    return memo;
  }
}
