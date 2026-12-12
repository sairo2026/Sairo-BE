package com.sairo.be.global.port;

public interface OfficeConsentRestriction {

  /** 재위탁 필수 동의가 없어 고객 개인정보의 사무소 쪽 신규 저장·수정을 막아야 하는지 돌려준다. */
  boolean customerDataWriteBlocked(Long officeId);
}
