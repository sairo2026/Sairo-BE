package com.sairo.be.domain.contract.repository;

import com.sairo.be.domain.contract.entity.ContractNoticeKind;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class ContractNoticeTimingRepository {

  public record TimingRow(
      Long officeId, ContractNoticeKind kind, List<Integer> leadDays, Instant changedAt) {}

  private static final String SELECT =
      "SELECT office_id, notice_kind, lead_days, changed_at FROM contract_notice_timing";

  private final JdbcClient jdbcClient;

  public ContractNoticeTimingRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<TimingRow> findByOffices(Collection<Long> officeIds) {
    if (officeIds.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(SELECT + " WHERE office_id IN (:offices)")
        .param("offices", officeIds)
        .query((rs, rowNum) -> row(rs))
        .list();
  }

  public List<TimingRow> findByOffice(Long officeId) {
    return jdbcClient
        .sql(SELECT + " WHERE office_id = :office")
        .param("office", officeId)
        .query((rs, rowNum) -> row(rs))
        .list();
  }

  public void save(
      Long officeId,
      ContractNoticeKind kind,
      List<Integer> leadDays,
      Instant changedAt,
      Long membershipId) {
    jdbcClient
        .sql(
            "INSERT INTO contract_notice_timing (office_id, notice_kind, lead_days, changed_at,"
                + " changed_by_membership_id) VALUES (:office, :kind, :days, :changed, :member) ON"
                + " CONFLICT (office_id, notice_kind) DO UPDATE SET lead_days ="
                + " excluded.lead_days, changed_at = excluded.changed_at,"
                + " changed_by_membership_id = excluded.changed_by_membership_id")
        .param("office", officeId)
        .param("kind", kind.name())
        .param(
            "days",
            leadDays == null
                ? null
                : leadDays.stream().map(Integer::shortValue).toArray(Short[]::new))
        .param("changed", Timestamp.from(changedAt))
        .param("member", membershipId)
        .update();
  }

  public Map<Long, Instant> dateChangedAt(Collection<Long> contractIds, String snapshotKey) {
    Map<Long, Instant> result = new HashMap<>();
    if (contractIds.isEmpty()) {
      return result;
    }
    jdbcClient
        .sql(
            "SELECT contract_id, max(recorded_at) AS revised_at FROM contract_revision WHERE"
                + " contract_id IN (:ids) AND previous_snapshot ->> CAST(:key AS text) IS"
                + " DISTINCT FROM current_snapshot ->> CAST(:key AS text) GROUP BY contract_id")
        .param("ids", contractIds)
        .param("key", snapshotKey)
        .query(
            rs -> {
              result.put(rs.getLong("contract_id"), rs.getTimestamp("revised_at").toInstant());
            });
    return result;
  }

  private static TimingRow row(ResultSet rs) throws SQLException {
    Array days = rs.getArray("lead_days");
    return new TimingRow(
        rs.getLong("office_id"),
        ContractNoticeKind.valueOf(rs.getString("notice_kind")),
        days == null
            ? null
            : Arrays.stream((Object[]) days.getArray())
                .map(value -> ((Number) value).intValue())
                .toList(),
        rs.getTimestamp("changed_at").toInstant());
  }
}
