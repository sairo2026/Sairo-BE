package com.sairo.be.global.port;

/** 공급자가 발송 요청을 거절했을 때의 예외다. 주소가 섞일 수 있는 공급자 메시지와 원인 예외는 담지 않고 분류와 코드만 남긴다. */
public class MailDeliveryException extends IllegalStateException {

  private final boolean permanent;
  private final boolean providerResponded;
  private final String code;

  public MailDeliveryException(boolean permanent, boolean providerResponded, String code) {
    super("메일 발송 요청이 받아들여지지 않았습니다. 구분 " + (permanent ? "영구" : "일시") + ", 코드 " + code);
    this.permanent = permanent;
    this.providerResponded = providerResponded;
    this.code = code;
  }

  /** 공급자가 오류 응답을 돌려줬으면 true다. 연결 끊김처럼 응답이 없으면 공급자가 받았는지 알 수 없어 false이고 다시 보내면 중복될 수 있다. */
  public boolean providerResponded() {
    return providerResponded;
  }

  public boolean isPermanent() {
    return permanent;
  }

  public String code() {
    return code;
  }
}
