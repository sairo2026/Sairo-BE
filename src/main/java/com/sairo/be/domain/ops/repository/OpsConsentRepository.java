package com.sairo.be.domain.ops.repository;

import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class OpsConsentRepository {

  private final JdbcClient jdbc;

  public OpsConsentRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public boolean lockViewer(long operatorId, List<String> roles) {
    return jdbc.sql(
            """
            SELECT true FROM operator_account a
              JOIN operator_role_assignment r ON r.operator_account_id = a.id
             WHERE a.id = :operator AND a.status = 'ACTIVE' AND r.role IN (:roles)
             ORDER BY r.id LIMIT 1 FOR SHARE OF a, r
            """)
        .param("operator", operatorId)
        .param("roles", roles)
        .query(Boolean.class)
        .optional()
        .orElse(false);
  }

  public boolean officeExists(long officeId) {
    return jdbc.sql("SELECT EXISTS (SELECT FROM office WHERE id = :office)")
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }
}
