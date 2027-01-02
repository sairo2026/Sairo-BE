package com.sairo.be.domain.migration.repository;

import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class ImportSupportJdbcRepository {

  public record NamedMember(long membershipId, long userId, String name, boolean manageable) {}

  private final JdbcClient jdbcClient;

  public ImportSupportJdbcRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<String> findOperatorName(long operatorId) {
    return jdbcClient
        .sql("SELECT name FROM operator_account WHERE id = :id")
        .param("id", operatorId)
        .query(String.class)
        .optional();
  }

  public List<NamedMember> findNamedMembers(long officeId) {
    return namedMembers(officeId, " ORDER BY m.id");
  }

  public List<NamedMember> lockNamedMembers(long officeId) {
    return namedMembers(officeId, " ORDER BY u.id, m.id FOR SHARE OF u");
  }

  public Map<Long, Long> originalManagers(long officeId, List<Long> propertyIds, boolean lock) {
    if (propertyIds.isEmpty()) return Map.of();
    Map<Long, Long> managers = new HashMap<>();
    jdbcClient
        .sql(
            "SELECT id, managing_membership_id FROM property WHERE office_id = :office"
                + " AND deleted_at IS NULL AND managing_membership_id IS NOT NULL"
                + " AND id = ANY(CAST(:ids AS bigint[]))"
                + (lock ? " FOR SHARE" : ""))
        .param("office", officeId)
        .param("ids", propertyIds.toArray(Long[]::new))
        .query(
            rs -> {
              managers.put(rs.getLong(1), rs.getLong(2));
            });
    return managers;
  }

  private List<NamedMember> namedMembers(long officeId, String tail) {
    return jdbcClient
        .sql(
            "SELECT m.id, m.user_id, u.name, m.status = 'APPROVED' AND m.role IN ('OWNER', 'AGENT')"
                + " AND u.account_status = 'ACTIVE' FROM office_membership m"
                + " JOIN app_user u ON u.id = m.user_id WHERE m.office_id = :officeId"
                + " AND m.status NOT IN ('PENDING', 'REJECTED', 'CANCELLED') AND u.name IS NOT NULL"
                + tail)
        .param("officeId", officeId)
        .query(
            (rs, rowNum) ->
                new NamedMember(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getBoolean(4)))
        .list();
  }

  public Optional<StaffPrincipal> findMemberPrincipal(long membershipId, long officeId) {
    return jdbcClient
        .sql(
            "SELECT m.user_id, u.name, m.role FROM office_membership m"
                + " JOIN app_user u ON u.id = m.user_id"
                + " WHERE m.id = :membershipId AND m.office_id = :officeId"
                + " AND m.status = 'APPROVED'")
        .param("membershipId", membershipId)
        .param("officeId", officeId)
        .query(
            (rs, rowNum) ->
                new StaffPrincipal(
                    rs.getLong(1),
                    membershipId,
                    officeId,
                    rs.getString(2),
                    StaffRole.valueOf(rs.getString(3))))
        .optional();
  }

  public Optional<StaffPrincipal> findOwnerPrincipal(long membershipId, long officeId) {
    return jdbcClient
        .sql(
            "SELECT m.user_id, u.name FROM office_membership m JOIN app_user u ON u.id = m.user_id"
                + " WHERE m.id = :membershipId AND m.office_id = :officeId")
        .param("membershipId", membershipId)
        .param("officeId", officeId)
        .query(
            (rs, rowNum) ->
                new StaffPrincipal(
                    rs.getLong(1), membershipId, officeId, rs.getString(2), StaffRole.OWNER))
        .optional();
  }
}
