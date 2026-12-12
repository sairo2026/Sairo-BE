package com.sairo.be.domain.home.entity;

import java.util.Set;

/** 알림 이메일 전달 행의 상태와 사유 코드(last_error_code)를 해석하는 기준이며, DELIVERED는 공급자 접수일 뿐 수신 확인이 아니다. */
public final class NotificationDeliveryCodes {

  public static final String SUPERSEDED = "SUPERSEDED";
  public static final String NO_RECIPIENT_EMAIL = "NO_RECIPIENT_EMAIL";
  public static final String EMAIL_NOT_VERIFIED = "EMAIL_NOT_VERIFIED";
  public static final String RECIPIENT_NOT_AUTHORIZED = "RECIPIENT_NOT_AUTHORIZED";
  public static final String OUTCOME_UNKNOWN = "OUTCOME_UNKNOWN";
  public static final String SEND_IN_PROGRESS = "SEND_IN_PROGRESS";

  public static final String STATUS_PENDING = "PENDING";
  public static final String STATUS_DELIVERED = "DELIVERED";
  public static final String STATUS_FAILED = "FAILED";
  public static final String STATUS_ABANDONED = "ABANDONED";

  private static final Set<String> NOT_SENT_BY_POLICY =
      Set.of(SUPERSEDED, NO_RECIPIENT_EMAIL, EMAIL_NOT_VERIFIED, RECIPIENT_NOT_AUTHORIZED);

  /** 운영자가 전달 행을 읽을 때 쓰는 큰 분류다. */
  public enum Kind {
    PENDING,
    ACCEPTED_BY_PROVIDER,
    NOT_SENT_BY_POLICY,
    OUTCOME_UNKNOWN,
    FAILED
  }

  private NotificationDeliveryCodes() {}

  public static Kind kindOf(String status, String errorCode) {
    if (STATUS_PENDING.equals(status)) {
      return Kind.PENDING;
    }
    if (STATUS_DELIVERED.equals(status)) {
      return Kind.ACCEPTED_BY_PROVIDER;
    }
    if (OUTCOME_UNKNOWN.equals(errorCode)) {
      return Kind.OUTCOME_UNKNOWN;
    }
    if (errorCode != null && NOT_SENT_BY_POLICY.contains(errorCode)) {
      return Kind.NOT_SENT_BY_POLICY;
    }
    return Kind.FAILED;
  }
}
