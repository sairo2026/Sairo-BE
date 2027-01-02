package com.sairo.be.domain.home.entity;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public enum PushCategory {
  OFFICE(
      true,
      "사무소 안내",
      "확인할 사무소 소식이 있습니다.",
      NotificationType.OFFICE_REVIEW,
      NotificationType.MEMBERSHIP_APPROVAL_NEEDED,
      NotificationType.INVITATION,
      NotificationType.MEMBERSHIP_RESULT,
      NotificationType.OWNER_TRANSFER),
  SECURITY(true, "보안 안내", "계정과 관련해 확인할 내용이 있습니다.", NotificationType.SECURITY_ALERT),
  BILLING(
      true,
      "이용 안내",
      "구독과 결제에 관해 확인할 내용이 있습니다.",
      NotificationType.TRIAL_ENDING,
      NotificationType.PLAN_CHANGED,
      NotificationType.PAYMENT),
  SERVICE(
      true,
      "서비스 안내",
      "확인이 필요한 서비스 안내가 있습니다.",
      NotificationType.RETURN_SCHEDULED,
      NotificationType.DELETION_SCHEDULED,
      NotificationType.TERMS_CHANGED,
      NotificationType.PRIVACY_REQUEST),
  VISIT(
      false,
      "방문 안내",
      "방문 일정에 새 소식이 있습니다.",
      NotificationType.VISIT_SCHEDULED,
      NotificationType.VISIT_CONFIRMED,
      NotificationType.VISIT_RESCHEDULE_NEEDED,
      NotificationType.VISIT_COMPLETION_PENDING,
      NotificationType.VISIT_SUPERVISION_CHECK),
  ASSIGNMENT(false, "업무 안내", "담당 업무가 바뀌었습니다.", NotificationType.ASSIGNEE_CHANGED),
  CONTRACT(
      false,
      "계약 안내",
      "다가오는 계약 일정이 있습니다.",
      NotificationType.CONTRACT_EXPIRY,
      NotificationType.CONTRACT_SCHEDULE_DUE),
  DATA(false, "자료 안내", "자료 작업 결과를 확인해 주세요.", NotificationType.EXPORT_SCHEDULE),
  SUPPORT(false, "문의 안내", "문의에 답변이 도착했습니다.", NotificationType.SUPPORT_REPLY);

  private final boolean mandatory;
  private final String title;
  private final String body;
  private final Set<NotificationType> types;

  PushCategory(boolean mandatory, String title, String body, NotificationType... types) {
    this.mandatory = mandatory;
    this.title = title;
    this.body = body;
    this.types = EnumSet.copyOf(List.of(types));
  }

  public boolean mandatory() {
    return mandatory;
  }

  public String title() {
    return title;
  }

  public String body() {
    return body;
  }

  public List<String> typeNames() {
    return types.stream().map(Enum::name).toList();
  }

  public static List<String> pushedTypes() {
    return Arrays.stream(values()).flatMap(category -> category.typeNames().stream()).toList();
  }

  public static Optional<PushCategory> ofType(String type) {
    return Arrays.stream(values())
        .filter(category -> category.typeNames().contains(type))
        .findFirst();
  }

  public static List<PushCategory> optional() {
    return Arrays.stream(values()).filter(category -> !category.mandatory).toList();
  }
}
