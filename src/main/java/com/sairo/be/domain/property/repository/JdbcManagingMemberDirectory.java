package com.sairo.be.domain.property.repository;

import com.sairo.be.domain.property.service.ManagingMemberDirectory;
import com.sairo.be.global.support.WithdrawnMemberDisplay;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class JdbcManagingMemberDirectory implements ManagingMemberDirectory {

  private final JdbcClient jdbcClient;

  public JdbcManagingMemberDirectory(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  @Override
  public Optional<Long> approvedOwner(Long officeId) {
    return jdbcClient
        .sql(
            """
            SELECT m.id FROM office_membership m JOIN app_user u ON u.id = m.user_id
            WHERE m.office_id = :office AND m.status = 'APPROVED' AND m.role = 'OWNER'
              AND u.account_status = 'ACTIVE'
            ORDER BY m.id LIMIT 1
            """)
        .param("office", officeId)
        .query(Long.class)
        .optional();
  }

  @Override
  public Optional<ManagingMember> find(Long membershipId) {
    return jdbcClient
        .sql(
            "SELECT m.id, m.office_id, m.role, m.status, u.name, m.legal_identity,"
                + " EXISTS (SELECT 1 FROM employment_roster r WHERE r.membership_id = m.id"
                + " AND r.legal_qualification = 'AGENT' AND r.employment_start_date <="
                + " CURRENT_DATE AND (r.employment_end_date IS NULL"
                + " OR r.employment_end_date >= CURRENT_DATE)) AS roster_qualified,"
                + " (u.account_status = 'WITHDRAWN') AS withdrawn, m.withdrawn_alias_no,"
                + " (u.account_status = 'ACTIVE') AS account_active"
                + " FROM office_membership m JOIN app_user u ON u.id = m.user_id"
                + " WHERE m.id = :id")
        .param("id", membershipId)
        .query(
            (rs, rowNum) ->
                new ManagingMember(
                    rs.getLong("id"),
                    rs.getLong("office_id"),
                    rs.getString("role"),
                    rs.getString("status"),
                    WithdrawnMemberDisplay.name(
                        rs.getBoolean("withdrawn"),
                        rs.getString("name"),
                        (Integer) rs.getObject("withdrawn_alias_no")),
                    rs.getBoolean("roster_qualified"),
                    rs.getString("legal_identity"),
                    rs.getBoolean("account_active")))
        .optional();
  }
}
