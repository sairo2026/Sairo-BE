package com.sairo.be.domain.office.service;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class InternalTestOfficeMembers {

  private final JdbcClient jdbcClient;

  public InternalTestOfficeMembers(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public boolean isInternalTest(long officeId) {
    return jdbcClient
        .sql(
            "SELECT internal_test_id IS NOT NULL OR billing_internal_test_office(id) FROM office"
                + " WHERE id = :office")
        .param("office", officeId)
        .query(Boolean.class)
        .optional()
        .orElse(false);
  }

  public boolean isDesignatedStaff(long officeId, long userId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (SELECT 1 FROM internal_test_office_application
              WHERE office_id = :office AND staff_user_id = :user AND decision = 'APPROVED')
            """)
        .param("office", officeId)
        .param("user", userId)
        .query(Boolean.class)
        .single();
  }

  public boolean isClosedTo(long officeId, long userId) {
    return isInternalTest(officeId) && !isDesignatedStaff(officeId, userId);
  }
}
