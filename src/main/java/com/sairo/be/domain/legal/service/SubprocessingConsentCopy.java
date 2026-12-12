package com.sairo.be.domain.legal.service;

import com.sairo.be.global.support.HmacSupport;

/** 재위탁 동의 체크 항목 문구다. 법률 검토 전 후보이며 확정 문구는 DOCS가 정하면 버전 키를 올려 바꾼다. */
public final class SubprocessingConsentCopy {

  public static final String VERSION = "SUBPROC-COPY-C2";
  public static final String STATUS = "CANDIDATE_UNAPPROVED";

  private SubprocessingConsentCopy() {}

  public static String label(SubprocessingPurpose purpose) {
    return switch (purpose) {
      case SERVICE_INFRA -> "서비스 운영을 위한 재위탁에 동의합니다. (필수)";
      case CUSTOMER_EMAIL_VERIFICATION ->
          "고객 이메일 인증 발송을 위한 재위탁에 동의합니다. (선택) 수탁자: Amazon Web Services Korea LLC,"
              + " 서비스: Amazon SES, 처리 위치: 서울 리전, 처리 국가: 대한민국";
    };
  }

  public static String labelSha256(SubprocessingPurpose purpose) {
    return HmacSupport.sha256Hex(VERSION + "|" + purpose.name() + "|" + label(purpose));
  }
}
