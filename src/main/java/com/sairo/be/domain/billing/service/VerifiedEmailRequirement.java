package com.sairo.be.domain.billing.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 유료 이용 계약과 정상가 전환 동의 전에, 필수 통지를 받을 인증된 로그인 이메일이 대표 계정에 있는지 본다. */
final class VerifiedEmailRequirement {

  private VerifiedEmailRequirement() {}

  static void require(JdbcClient jdbc, Long userId) {
    boolean verified =
        userId != null
            && Boolean.TRUE.equals(
                jdbc.sql(
                        "SELECT EXISTS (SELECT 1 FROM app_user WHERE id = :id AND account_status ="
                            + " 'ACTIVE' AND email IS NOT NULL AND email_verified_at IS NOT NULL)")
                    .param("id", userId)
                    .query(Boolean.class)
                    .single());
    if (!verified) {
      throw new BusinessException(ErrorCode.VERIFIED_EMAIL_REQUIRED);
    }
  }
}
