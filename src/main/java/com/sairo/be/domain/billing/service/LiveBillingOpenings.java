package com.sairo.be.domain.billing.service;

import com.sairo.be.global.support.AdvisoryLock;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 운영자가 사무소 단위로 연 실결제 개방 상태다. 환경 허용 목록에 더해서만 쓰이며 캐시 없이 매번 최신 이력 행을 읽는다. */
@Profile("!migrate")
@Component
public class LiveBillingOpenings {

  public static final String LOCK_PREFIX = "billing:live-office-opening:";

  private final JdbcClient jdbcClient;
  private final AdvisoryLock advisoryLock;
  private final Set<Long> internalTestPaymentOfficeIds;

  public LiveBillingOpenings(
      JdbcClient jdbcClient,
      AdvisoryLock advisoryLock,
      @Value("${sairo.billing.internal-test-payment-office-ids:}")
          List<Long> internalTestPaymentOfficeIds) {
    this.jdbcClient = jdbcClient;
    this.advisoryLock = advisoryLock;
    this.internalTestPaymentOfficeIds =
        internalTestPaymentOfficeIds == null ? Set.of() : Set.copyOf(internalTestPaymentOfficeIds);
  }

  public void lockSharedForTransaction(Long officeId) {
    advisoryLock.lockSharedForTransaction(LOCK_PREFIX + officeId);
    advisoryLock.lockSharedForTransaction(InternalTestOffices.LOCK_PREFIX + officeId);
  }

  public boolean isNewInternalTestOffice(Long officeId) {
    return officeId != null
        && jdbcClient
            .sql("SELECT internal_test_id IS NOT NULL FROM office WHERE id = :office")
            .param("office", officeId)
            .query(Boolean.class)
            .optional()
            .orElse(false);
  }

  public boolean isClassifiedInternalTestOffice(Long officeId) {
    return officeId != null
        && Boolean.TRUE.equals(
            jdbcClient
                .sql("SELECT billing_internal_test_office(:office)")
                .param("office", officeId)
                .query(Boolean.class)
                .single());
  }

  public boolean internalTestPaymentApproved(Long officeId) {
    return officeId != null && internalTestPaymentOfficeIds.contains(officeId);
  }

  public boolean internalTestManualPaymentOpen(Long officeId) {
    return internalTestPaymentApproved(officeId) && isOpen(officeId);
  }

  public boolean isOpen(Long officeId) {
    if (officeId == null) {
      return false;
    }
    return Boolean.TRUE.equals(
        jdbcClient
            .sql("SELECT billing_live_office_open(:office)")
            .param("office", officeId)
            .query(Boolean.class)
            .single());
  }

  public boolean anyOpen() {
    return Boolean.TRUE.equals(
        jdbcClient
            .sql(
                """
                SELECT EXISTS (
                    SELECT 1 FROM (
                        SELECT DISTINCT ON (office_id) action
                          FROM billing_live_office_opening_event
                         ORDER BY office_id, id DESC) latest
                     WHERE action = 'OPEN')
                """)
            .query(Boolean.class)
            .single());
  }
}
