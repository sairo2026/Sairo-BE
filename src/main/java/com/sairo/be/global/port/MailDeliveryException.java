package com.sairo.be.global.port;

/** 공급자가 발송 요청을 거절했을 때의 예외다. 주소가 섞일 수 있는 공급자 메시지와 원인 예외는 담지 않고 분류와 코드만 남긴다. */
public class MailDeliveryException extends IllegalStateException {

  public static final String SUPPRESSED = "APPLICATION_MAIL_SUPPRESSED";

  private final boolean permanent;
  private final boolean providerResponded;
  private final boolean requestNotSent;
  private final boolean outcomeUnknown;
  private final String code;

  public MailDeliveryException(boolean permanent, boolean providerResponded, String code) {
    this(permanent, providerResponded, false, code);
  }

  public MailDeliveryException(
      boolean permanent, boolean providerResponded, boolean requestNotSent, String code) {
    this(permanent, providerResponded, requestNotSent, !providerResponded && !requestNotSent, code);
  }

  private MailDeliveryException(
      boolean permanent,
      boolean providerResponded,
      boolean requestNotSent,
      boolean outcomeUnknown,
      String code) {
    super("메일 발송 요청이 받아들여지지 않았습니다. 구분 " + (permanent ? "영구" : "일시") + ", 코드 " + code);
    this.permanent = permanent;
    this.providerResponded = providerResponded;
    this.requestNotSent = requestNotSent;
    this.outcomeUnknown = outcomeUnknown;
    this.code = code;
  }

  public static MailDeliveryException uncertainProviderOutcome(String code) {
    return new MailDeliveryException(false, true, false, true, code);
  }

  /** 공급자가 오류 응답을 돌려줬으면 true다. 연결 끊김처럼 응답이 없으면 공급자가 받았는지 알 수 없어 false이고 다시 보내면 중복될 수 있다. */
  public boolean providerResponded() {
    return providerResponded;
  }

  /** 요청이 서버로 가지 않았음이 확실하면 true다. 다시 보내도 중복되지 않는다. */
  public boolean requestNotSent() {
    return requestNotSent;
  }

  /** 서버가 받았는지 알 수 없으면 true다. 응답도 없고 요청이 가지 않았다는 확신도 없는 경우다. */
  public boolean outcomeUnknown() {
    return outcomeUnknown;
  }

  public boolean isPermanent() {
    return permanent;
  }

  public String code() {
    return code;
  }
}
