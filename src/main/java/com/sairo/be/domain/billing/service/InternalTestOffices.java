package com.sairo.be.domain.billing.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import java.util.HashSet;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 운영자가 내부 시험으로 분류한 사무소다. 실청구 허용 목록과 별개이며 자동 청구·안내 배치의 대상에서 빼는 데만 쓴다. 청구와 분류는 구독, 청구서, 개방, 분류 순으로
 * 잠근다.
 */
@Profile("!migrate")
@Component
public class InternalTestOffices {

  public static final String LOCK_PREFIX = "billing:internal-test-office:";

  private final JdbcClient jdbcClient;
  private final AdvisoryLock advisoryLock;

  public InternalTestOffices(JdbcClient jdbcClient, AdvisoryLock advisoryLock) {
    this.jdbcClient = jdbcClient;
    this.advisoryLock = advisoryLock;
  }

  public void requireAutomaticBillingAllowed(long officeId) {
    advisoryLock.lockSharedForTransaction(LOCK_PREFIX + officeId);
    if (isInternalTest(officeId)) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  public Set<Long> ids() {
    return new HashSet<>(
        jdbcClient
            .sql(
                """
                SELECT office_id FROM (
                    SELECT DISTINCT ON (office_id) office_id, action
                      FROM billing_internal_test_office_event
                     ORDER BY office_id, id DESC) latest
                 WHERE action = 'CLASSIFY'
                """)
            .query(Long.class)
            .list());
  }

  public boolean isInternalTest(long officeId) {
    return Boolean.TRUE.equals(
        jdbcClient
            .sql("SELECT billing_internal_test_office(:office)")
            .param("office", officeId)
            .query(Boolean.class)
            .single());
  }
}
