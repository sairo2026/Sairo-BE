package com.sairo.be.domain.support.service;

import com.sairo.be.global.support.HmacSupport;
import java.text.Normalizer;

/**
 * 도입 문의 접수 때 보여 주는 개인정보 안내다. 내부 확정 문구이며 외부 법률 검토 완료를 뜻하지 않는다. 해시는 본문을 NFC·LF·앞뒤 공백 제거한 UTF-8
 * SHA-256이다.
 */
public final class EnterpriseLeadNotice {

  public static final String CODE = "ENTERPRISE_LEAD_NOTICE";
  public static final String VERSION = "1";
  public static final String STATUS = "INTERNAL_CONFIRMED";
  public static final String TEXT =
      "도입 상담과 견적 안내를 위해 회사·사무소 이름, 담당자 이름, 이메일, 연락처, 문의 내용을 받습니다. "
          + "이 정보는 상담이 끝나면 지체 없이 삭제하며 마지막 응대 후 1년을 넘겨 보관하지 않습니다. "
          + "광고에는 쓰지 않습니다. 필수 항목을 입력하지 않으면 문의를 접수할 수 없습니다. "
          + "자세한 내용은 개인정보처리방침에서 확인할 수 있습니다.";
  public static final String SHA256 =
      HmacSupport.sha256Hex(
          Normalizer.normalize(TEXT, Normalizer.Form.NFC).replace("\r\n", "\n").strip());

  private EnterpriseLeadNotice() {}
}
