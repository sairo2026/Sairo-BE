package com.sairo.be.domain.visit.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class VisitContactRecordRepository {

  public record Row(
      Long id,
      Long coordinationId,
      Long propertyId,
      String recordKind,
      String contactParty,
      String contactMethod,
      Instant visitStartsAt,
      boolean outsideApprovedTime,
      String approverConsentMethod,
      Instant approverConsentedAt,
      String memo,
      Long recordedByMembershipId,
      Instant recordedAt) {}

  private static final String COLUMNS =
      "id, coordination_id, property_id, record_kind, contact_party, contact_method,"
          + " visit_starts_at, outside_approved_time, approver_consent_method,"
          + " approver_consented_at, memo, recorded_by_membership_id, recorded_at";

  private final JdbcClient jdbcClient;

  public VisitContactRecordRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Row insert(Long officeId, Row row) {
    return jdbcClient
        .sql(
            "INSERT INTO visit_contact_record (office_id, coordination_id, property_id,"
                + " record_kind, contact_party, contact_method, visit_starts_at,"
                + " outside_approved_time, approver_consent_method, approver_consented_at, memo,"
                + " recorded_by_membership_id, recorded_at) VALUES (:office, :coordination,"
                + " :property, :kind, :party, :method, :startsAt, :outside, :consentMethod,"
                + " :consentedAt, :memo, :member, :recordedAt) RETURNING "
                + COLUMNS)
        .param("office", officeId)
        .param("coordination", row.coordinationId())
        .param("property", row.propertyId())
        .param("kind", row.recordKind())
        .param("party", row.contactParty())
        .param("method", row.contactMethod())
        .param("startsAt", timestamp(row.visitStartsAt()))
        .param("outside", row.outsideApprovedTime())
        .param("consentMethod", row.approverConsentMethod())
        .param("consentedAt", timestamp(row.approverConsentedAt()))
        .param("memo", row.memo())
        .param("member", row.recordedByMembershipId())
        .param("recordedAt", timestamp(row.recordedAt()))
        .query((rs, rowNum) -> map(rs))
        .single();
  }

  public List<Row> list(Long officeId, Long coordinationId) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM visit_contact_record WHERE office_id = :office AND coordination_id ="
                + " :coordination ORDER BY recorded_at DESC, id DESC")
        .param("office", officeId)
        .param("coordination", coordinationId)
        .query((rs, rowNum) -> map(rs))
        .list();
  }

  public boolean isCandidate(Long coordinationId, Long propertyId, Long officeId) {
    Integer count =
        jdbcClient
            .sql(
                "SELECT count(*) FROM visit_candidate_property c JOIN property p ON p.id ="
                    + " c.property_id WHERE c.coordination_id = :coordination AND c.property_id ="
                    + " :property AND p.office_id = :office")
            .param("coordination", coordinationId)
            .param("property", propertyId)
            .param("office", officeId)
            .query(Integer.class)
            .single();
    return count != null && count > 0;
  }

  private static Row map(java.sql.ResultSet rs) throws java.sql.SQLException {
    return new Row(
        rs.getLong("id"),
        rs.getLong("coordination_id"),
        rs.getObject("property_id", Long.class),
        rs.getString("record_kind"),
        rs.getString("contact_party"),
        rs.getString("contact_method"),
        rs.getTimestamp("visit_starts_at").toInstant(),
        rs.getBoolean("outside_approved_time"),
        rs.getString("approver_consent_method"),
        instant(rs.getTimestamp("approver_consented_at")),
        rs.getString("memo"),
        rs.getLong("recorded_by_membership_id"),
        rs.getTimestamp("recorded_at").toInstant());
  }

  private static Instant instant(Timestamp value) {
    return value == null ? null : value.toInstant();
  }

  private static Timestamp timestamp(Instant value) {
    return value == null ? null : Timestamp.from(value);
  }
}
