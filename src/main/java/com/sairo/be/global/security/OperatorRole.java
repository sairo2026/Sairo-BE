package com.sairo.be.global.security;

public enum OperatorRole {
  SECURITY_ADMIN,
  REVIEW,
  SUPPORT,
  BILLING,
  MIGRATION,
  PRIVACY,
  OPS,
  EXEC_VIEW,
  /**
   * 대표 단독 운영 권한이다. 두 운영자 승인 절차를 혼자 마칠 수 있지만 다른 역할을 대신하지는 않는다. 초대·일반 역할 배정으로는 줄 수 없고 마이그레이터 함수나 다른
   * 대표만 주고 회수한다.
   */
  REPRESENTATIVE
}
