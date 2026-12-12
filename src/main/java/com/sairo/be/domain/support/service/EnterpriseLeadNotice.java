package com.sairo.be.domain.support.service;

import com.sairo.be.global.support.HmacSupport;

/** 도입 문의 접수 때 보여 주는 개인정보 안내의 키·버전·본문 해시다. 본문은 DOCS가 확정 문구를 주기 전까지 후보이며 확정되면 버전을 올린다. */
public final class EnterpriseLeadNotice {

  public static final String CODE = "ENTERPRISE_LEAD_NOTICE";
  public static final String VERSION = "v1";
  public static final String STATUS = "CANDIDATE_PENDING_DOCS";
  public static final String TEXT =
      "수집 항목: 회사명, 담당자 이름·연락처·이메일, 문의 내용. 이용 목적: 도입 문의 응대와 견적. "
          + "문의가 끝나면 5일 안에 파기하고, 응대가 이어지는 동안에도 마지막 응대 후 1년을 넘기지 않습니다.";
  public static final String SHA256 = HmacSupport.sha256Hex(CODE + "|" + VERSION + "|" + TEXT);

  private EnterpriseLeadNotice() {}
}
