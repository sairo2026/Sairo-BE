package com.sairo.be.domain.auth.repository;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class UnusedAccountRepository {

  private final JdbcClient jdbcClient;

  public UnusedAccountRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public boolean isUnused(long userId) {
    return jdbcClient
        .sql(
            """
            SELECT NOT EXISTS (SELECT 1 FROM office_membership WHERE user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM office_registration WHERE applicant_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM support_inquiry WHERE requester_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM privacy_request WHERE requester_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM return_grant WHERE granted_to_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM archive_grant WHERE granted_to_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM member_emergency_suspension WHERE user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM internal_test_office_application
                                WHERE applicant_user_id = :id OR staff_user_id = :id)
            """)
        .param("id", userId)
        .query(Boolean.class)
        .single();
  }
}
