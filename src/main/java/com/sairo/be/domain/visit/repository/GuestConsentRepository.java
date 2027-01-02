package com.sairo.be.domain.visit.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class GuestConsentRepository {

  public record Event(
      long id,
      Long officeId,
      String purposeCode,
      String eventType,
      String copyVersion,
      String copySha256,
      String noticeCode,
      String noticeVersion,
      String providerListVersion,
      String providerScope,
      Instant recordedAt) {}

  public record NewEvent(
      Long officeId,
      String subjectHmac,
      String linkKind,
      Long linkId,
      String purposeCode,
      String eventType,
      String withdrawalChannel,
      String copyVersion,
      String copySha256,
      String noticeCode,
      String noticeVersion,
      String providerListVersion,
      String providerScope,
      Instant recordedAt) {}

  public record CoordinationOwner(Long officeId, Long customerId) {}

  private static final String COLUMNS =
      "id, office_id, purpose_code, event_type, copy_version, copy_sha256, notice_code,"
          + " notice_version, provider_list_version, provider_scope, recorded_at";

  private final JdbcClient jdbcClient;

  public GuestConsentRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<CoordinationOwner> coordinationOwner(Long coordinationId) {
    return jdbcClient
        .sql(
            "SELECT office_id, customer_id FROM visit_coordination WHERE id = :id AND customer_id"
                + " IS NOT NULL")
        .param("id", coordinationId)
        .query((rs, i) -> new CoordinationOwner(rs.getLong("office_id"), rs.getLong("customer_id")))
        .optional();
  }

  public Optional<Event> latest(Long officeId, String subjectHmac, String purposeCode) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM guest_privacy_consent_event WHERE office_id = :officeId AND"
                + " subject_hmac = :subject AND purpose_code = :purpose ORDER BY id DESC LIMIT 1")
        .param("officeId", officeId)
        .param("subject", subjectHmac)
        .param("purpose", purposeCode)
        .query(GuestConsentRepository::map)
        .optional();
  }

  public Optional<Event> latestWithdrawal(
      Long officeId, List<String> subjectHmacs, String purposeCode) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM unnest(CAST(:subjects AS bpchar[])) AS person(subject) CROSS JOIN LATERAL"
                + " (SELECT e.* FROM guest_privacy_consent_event e WHERE e.office_id = :officeId"
                + " AND e.subject_hmac = person.subject AND e.purpose_code = :purpose ORDER BY e.id"
                + " DESC LIMIT 1) latest WHERE event_type = 'WITHDRAWAL' ORDER BY id DESC LIMIT 1")
        .param("officeId", officeId)
        .param("subjects", subjectHmacs.toArray(String[]::new))
        .param("purpose", purposeCode)
        .query(GuestConsentRepository::map)
        .optional();
  }

  public List<Event> history(Long officeId, String subjectHmac, String purposeCode) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM guest_privacy_consent_event WHERE office_id = :officeId AND"
                + " subject_hmac = :subject AND purpose_code = :purpose ORDER BY id")
        .param("officeId", officeId)
        .param("subject", subjectHmac)
        .param("purpose", purposeCode)
        .query(GuestConsentRepository::map)
        .list();
  }

  public void insert(NewEvent event) {
    jdbcClient
        .sql(
            "INSERT INTO guest_privacy_consent_event (office_id, subject_type, subject_hmac,"
                + " link_kind, link_id, purpose_code, legal_basis, requirement_type, event_type,"
                + " withdrawal_channel, copy_version, copy_sha256, notice_code, notice_version,"
                + " provider_list_version, provider_scope, recorded_at) VALUES (:officeId,"
                + " 'CUSTOMER', :subject, :linkKind, :linkId, :purpose, 'CONSENT', 'OPTIONAL',"
                + " :eventType, :channel, :copyVersion, :copySha, :noticeCode, :noticeVersion,"
                + " :providerVersion, :providerScope, :recordedAt)")
        .param("officeId", event.officeId())
        .param("subject", event.subjectHmac())
        .param("linkKind", event.linkKind())
        .param("linkId", event.linkId())
        .param("purpose", event.purposeCode())
        .param("eventType", event.eventType())
        .param("channel", event.withdrawalChannel())
        .param("copyVersion", event.copyVersion())
        .param("copySha", event.copySha256())
        .param("noticeCode", event.noticeCode())
        .param("noticeVersion", event.noticeVersion())
        .param("providerVersion", event.providerListVersion())
        .param("providerScope", event.providerScope())
        .param("recordedAt", Timestamp.from(event.recordedAt()))
        .update();
  }

  private static Event map(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
    return new Event(
        rs.getLong("id"),
        rs.getLong("office_id"),
        rs.getString("purpose_code"),
        rs.getString("event_type"),
        rs.getString("copy_version"),
        rs.getString("copy_sha256"),
        rs.getString("notice_code"),
        rs.getString("notice_version"),
        rs.getString("provider_list_version"),
        rs.getString("provider_scope"),
        rs.getTimestamp("recorded_at").toInstant());
  }
}
