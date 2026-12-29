package com.sairo.be.domain.contract.repository;

import com.sairo.be.domain.contract.entity.ContractChecklistKind;
import com.sairo.be.domain.contract.entity.ContractChecklistStatus;
import com.sairo.be.global.support.WithdrawnMemberDisplay;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class ContractChecklistRepository {

  public record CheckRow(
      ContractChecklistStatus status, long version, Instant recordedAt, String recordedByName) {}

  private final JdbcClient jdbcClient;

  public ContractChecklistRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Set<ContractChecklistKind> activeKinds(Long officeId) {
    Set<ContractChecklistKind> kinds = EnumSet.noneOf(ContractChecklistKind.class);
    jdbcClient
        .sql(
            "SELECT item_kind FROM contract_checklist_setting WHERE office_id = :office AND active")
        .param("office", officeId)
        .query(String.class)
        .list()
        .forEach(kind -> kinds.add(ContractChecklistKind.valueOf(kind)));
    return kinds;
  }

  public void saveSetting(
      Long officeId, ContractChecklistKind kind, boolean active, Long membershipId, Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO contract_checklist_setting AS s (office_id, item_kind, active, changed_at,"
                + " changed_by_membership_id) VALUES (:office, :kind, :active, :now, :member) ON"
                + " CONFLICT (office_id, item_kind) DO UPDATE SET active = excluded.active,"
                + " changed_at = excluded.changed_at, changed_by_membership_id ="
                + " excluded.changed_by_membership_id WHERE s.active <> excluded.active")
        .param("office", officeId)
        .param("kind", kind.name())
        .param("active", active)
        .param("now", Timestamp.from(now))
        .param("member", membershipId)
        .update();
  }

  public Map<ContractChecklistKind, CheckRow> current(Long contractId) {
    Map<ContractChecklistKind, CheckRow> rows = new EnumMap<>(ContractChecklistKind.class);
    jdbcClient
        .sql(
            "SELECT r.item_kind, r.status, r.version, r.recorded_at, u.name AS member_name,"
                + " (u.account_status = 'WITHDRAWN') AS withdrawn, m.withdrawn_alias_no FROM"
                + " (SELECT DISTINCT ON (item_kind) item_kind, status, version, recorded_at,"
                + " recorded_by_membership_id FROM contract_checklist_record WHERE contract_id ="
                + " :contract ORDER BY item_kind, version DESC) r JOIN office_membership m ON m.id"
                + " = r.recorded_by_membership_id JOIN app_user u ON u.id = m.user_id")
        .param("contract", contractId)
        .query(
            rs -> {
              rows.put(
                  ContractChecklistKind.valueOf(rs.getString("item_kind")),
                  new CheckRow(
                      ContractChecklistStatus.valueOf(rs.getString("status")),
                      rs.getLong("version"),
                      rs.getTimestamp("recorded_at").toInstant(),
                      WithdrawnMemberDisplay.name(
                          rs.getBoolean("withdrawn"),
                          rs.getString("member_name"),
                          rs.getObject("withdrawn_alias_no", Integer.class))));
            });
    return rows;
  }

  public void insert(
      Long officeId,
      Long contractId,
      ContractChecklistKind kind,
      ContractChecklistStatus status,
      long version,
      Long membershipId,
      Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO contract_checklist_record (contract_id, item_kind, version, office_id,"
                + " status, recorded_at, recorded_by_membership_id) VALUES (:contract, :kind,"
                + " :version, :office, :status, :now, :member)")
        .param("contract", contractId)
        .param("kind", kind.name())
        .param("version", version)
        .param("office", officeId)
        .param("status", status.name())
        .param("now", Timestamp.from(now))
        .param("member", membershipId)
        .update();
  }
}
