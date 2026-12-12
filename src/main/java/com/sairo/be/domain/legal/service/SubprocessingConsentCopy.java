package com.sairo.be.domain.legal.service;

import com.sairo.be.global.support.HmacSupport;

/** 재위탁 동의 체크 항목 문구다. 내부 확정 문구이며 외부 법률 검토 완료를 뜻하지 않는다. 문구가 바뀌면 버전 키를 올린다. */
public final class SubprocessingConsentCopy {

  public static final String VERSION = "SUBPROC-COPY-C3";
  public static final String STATUS = "INTERNAL_CONFIRMED";

  private SubprocessingConsentCopy() {}

  public static String label(SubprocessingPurpose purpose) {
    return switch (purpose) {
      case SERVICE_INFRA ->
          "처리위탁 안내와 수탁사 목록에 적힌 서비스 운영 재위탁(서버, 데이터베이스, 파일 저장, 모니터링," + " 화면 제공, 전송 보호)에 동의합니다. (필수)";
      case CUSTOMER_EMAIL_VERIFICATION ->
          "고객 이메일 인증 발송을 위한 재위탁에 동의합니다. (선택) 수탁자: Amazon Web Services Korea LLC,"
              + " 서비스: Amazon SES, 처리 위치: 서울 리전, 처리 국가: 대한민국";
    };
  }

  public static String labelSha256(SubprocessingPurpose purpose) {
    return HmacSupport.sha256Hex(VERSION + "|" + purpose.name() + "|" + label(purpose));
  }
}
