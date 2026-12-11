package com.sairo.be.domain.billing.service;

import java.util.HashSet;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 운영자가 내부 시험으로 분류한 사무소다. 실청구 허용 목록과 별개이며 자동 청구·안내 배치의 대상에서 빼는 데만 쓴다. */
@Profile("!migrate")
@Component
public class InternalTestOffices {

  private final JdbcClient jdbcClient;

  public InternalTestOffices(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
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
