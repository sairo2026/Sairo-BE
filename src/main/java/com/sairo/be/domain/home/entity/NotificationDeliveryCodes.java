package com.sairo.be.domain.home.entity;

import java.util.Set;

/**
 * 알림 이메일 전달 행의 상태(status)와 사유 코드(last_error_code)를 해석하는 기준이다. 상태 값은 표 제약 때문에 PENDING, DELIVERED,
 * FAILED, ABANDONED 넷뿐이라 FAILED와 ABANDONED가 담는 서로 다른 뜻은 사유 코드로 구분한다. DELIVERED는 메일 공급자가 발송 요청을
 * 받아들였다는 뜻이며 받는 사람이 받았다는 확인이 아니다. 반송과 수신 확인은 이 서버가 받지 않으므로 확인 불가다.
 */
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
