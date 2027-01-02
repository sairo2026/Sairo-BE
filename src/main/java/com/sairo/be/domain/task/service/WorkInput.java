package com.sairo.be.domain.task.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.FieldErrorCode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;

final class WorkInput {

  static final int ITEM_LIMIT = 100;
  static final int MEMBER_LIMIT = 20;
  static final List<String> TYPES = List.of("CUSTOMER", "PROPERTY", "TASK");
  static final List<String> HANDOVER_TYPES =
      List.of("CUSTOMER", "PROPERTY", "TASK", "CONTRACT", "VISIT");
  static final List<String> LOCK_ORDER =
      List.of("VISIT", "TASK", "CUSTOMER", "PROPERTY", "CONTRACT");
  private static final Set<String> ITEM_KEYS = Set.of("targetType", "targetId", "version");

  record Ref(String type, long id, Long version) {}

  static final Comparator<Ref> LOCKING =
      Comparator.comparingInt((Ref ref) -> LOCK_ORDER.indexOf(ref.type()))
          .thenComparingLong(Ref::id);

  private WorkInput() {}

  static String type(String raw) {
    return type(raw, TYPES);
  }

  static String type(String raw, List<String> allowed) {
    String value = raw == null ? "" : raw.strip().toUpperCase(java.util.Locale.ROOT);
    if (!allowed.contains(value)) {
      throw CustomerInput.invalid(
          "targetType", FieldErrorCode.NOT_ALLOWED, String.join(", ", allowed) + " 중 하나여야 합니다.");
    }
    return value;
  }

  static Long idCursor(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      long id = Long.parseLong(raw);
      if (id > 0) {
        return id;
      }
    } catch (NumberFormatException e) {
      throw invalidCursor();
    }
    throw invalidCursor();
  }

  private static BusinessException invalidCursor() {
    return CustomerInput.invalid("cursor", FieldErrorCode.INVALID_FORMAT, "이동 위치가 올바르지 않습니다.");
  }

  static List<Ref> items(JsonNode body, boolean withVersion) {
    return items(body, withVersion, TYPES);
  }

  static List<Ref> items(JsonNode body, boolean withVersion, List<String> allowed) {
    if (CustomerInput.isNull(body, "items")) {
      throw CustomerInput.invalid("items", FieldErrorCode.REQUIRED, "필수 입력입니다.");
    }
    JsonNode node = body.get("items");
    if (!node.isArray() || node.size() == 0 || node.size() > ITEM_LIMIT) {
      throw CustomerInput.invalid(
          "items", FieldErrorCode.OUT_OF_RANGE, "1건 이상 " + ITEM_LIMIT + "건 이하의 배열이어야 합니다.");
    }
    List<Ref> refs = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (int i = 0; i < node.size(); i++) {
      JsonNode item = node.get(i);
      CustomerInput.requireObject(item, ITEM_KEYS);
      JsonNode typeNode = item.get("targetType");
      if (typeNode == null || !typeNode.isString()) {
        throw CustomerInput.invalid("items.targetType", FieldErrorCode.REQUIRED, "문자열이어야 합니다.");
      }
      String type = type(typeNode.asString(), allowed);
      Long id = CustomerInput.requiredLong(item, "targetId");
      Long version = withVersion ? CustomerInput.requiredLong(item, "version") : null;
      if (!seen.add(type + ":" + id)) {
        throw CustomerInput.invalid("items", FieldErrorCode.NOT_ALLOWED, "같은 대상을 두 번 보낼 수 없습니다.");
      }
      refs.add(new Ref(type, id, version));
    }
    refs.sort(LOCKING);
    return refs;
  }

  static List<Long> longs(JsonNode body, String key, boolean requireNonEmpty) {
    return longs(body, key, requireNonEmpty, MEMBER_LIMIT);
  }

  static List<Long> expectedShareMembers(JsonNode body) {
    // 공유 업무 생성자는 최대 인원의 참여자 목록에 별도로 추가될 수 있다.
    return longs(body, "expectedMembershipIds", false, MEMBER_LIMIT + 1);
  }

  private static List<Long> longs(JsonNode body, String key, boolean requireNonEmpty, int limit) {
    if (CustomerInput.isNull(body, key)) {
      throw CustomerInput.invalid(key, FieldErrorCode.REQUIRED, "필수 입력입니다.");
    }
    JsonNode node = body.get(key);
    if (!node.isArray() || node.size() > limit || (requireNonEmpty && node.size() == 0)) {
      throw CustomerInput.invalid(
          key, FieldErrorCode.OUT_OF_RANGE, "최대 " + limit + "명의 배열이어야 합니다.");
    }
    Set<Long> ids = new LinkedHashSet<>();
    for (int i = 0; i < node.size(); i++) {
      JsonNode item = node.get(i);
      if (!item.isIntegralNumber() || !item.canConvertToLong()) {
        throw CustomerInput.invalid(key, FieldErrorCode.TYPE_MISMATCH, "정수 배열이어야 합니다.");
      }
      ids.add(item.longValue());
    }
    return List.copyOf(ids);
  }
}
