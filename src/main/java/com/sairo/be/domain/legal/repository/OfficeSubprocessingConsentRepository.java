package com.sairo.be.domain.legal.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class OfficeSubprocessingConsentRepository {

  public record Event(
      Long id,
      Long officeId,
      String purposeCode,
      String requirementType,
      String eventType,
      String noticeVersion,
      String providerListVersion,
      String noticeSha256,
      String providerListSha256,
      String copyVersion,
      String copySha256,
      Long recordedByMembershipId,
      Instant recordedAt) {}

  public record NewEvent(
      Long officeId,
      String purposeCode,
      String requirementType,
      String eventType,
      String noticeVersion,
      String providerListVersion,
      String noticeSha256,
      String providerListSha256,
      String copyVersion,
      String copySha256,
      Long userId,
      Long membershipId,
      String recordedRole,
      Instant recordedAt) {}

  private static final String COLUMNS =
      "id, office_id, purpose_code, requirement_type, event_type, notice_version,"
          + " provider_list_version, notice_sha256, provider_list_sha256, copy_version,"
          + " copy_sha256, recorded_by_membership_id, recorded_at";

  private final JdbcClient jdbcClient;

  public OfficeSubprocessingConsentRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public boolean lockCurrentMember(long officeId, long membershipId, long userId, String role) {
    return jdbcClient
        .sql(
            """
            SELECT true FROM office_membership m JOIN app_user u ON u.id = m.user_id
             WHERE m.id = :member AND m.office_id = :office AND m.user_id = :user
               AND m.status = 'APPROVED' AND m.role = :role AND u.account_status = 'ACTIVE'
             FOR SHARE OF m, u
            """)
        .param("office", officeId)
        .param("member", membershipId)
        .param("user", userId)
        .param("role", role)
        .query(Boolean.class)
        .optional()
        .orElse(false);
  }

  public Event insert(NewEvent event) {
    return jdbcClient
        .sql(
            "INSERT INTO office_subprocessing_consent_event (office_id, purpose_code,"
                + " requirement_type, event_type, notice_version, provider_list_version,"
                + " notice_sha256, provider_list_sha256, copy_version, copy_sha256,"
                + " recorded_by_user_id, recorded_by_membership_id, recorded_role, recorded_at)"
                + " VALUES (:office, :purpose, :requirement, :type, :noticeVersion,"
                + " :providerVersion, :noticeSha, :providerSha, :copyVersion, :copySha, :user,"
                + " :membership, :recordedRole, :recordedAt) RETURNING "
                + COLUMNS)
        .param("office", event.officeId())
        .param("purpose", event.purposeCode())
        .param("requirement", event.requirementType())
        .param("type", event.eventType())
        .param("noticeVersion", event.noticeVersion())
        .param("providerVersion", event.providerListVersion())
        .param("noticeSha", event.noticeSha256())
        .param("providerSha", event.providerListSha256())
        .param("copyVersion", event.copyVersion())
        .param("copySha", event.copySha256())
        .param("user", event.userId())
        .param("membership", event.membershipId())
        .param("recordedRole", event.recordedRole())
        .param("recordedAt", Timestamp.from(event.recordedAt()))
        .query(this::map)
        .single();
  }

  public Optional<java.time.LocalDate> officeApprovedDate(Long officeId) {
    return jdbcClient
        .sql(
            "SELECT reviewed_at FROM office_registration WHERE resulting_office_id = :office"
                + " AND status IN ('APPROVED','REVOKED') AND reviewed_at IS NOT NULL")
        .param("office", officeId)
        .query(
            (rs, i) ->
                com.sairo.be.global.support.TimeRules.displayDate(
                    rs.getTimestamp("reviewed_at").toInstant()))
        .optional();
  }

  public Optional<Event> latest(Long officeId, String purposeCode) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM office_subprocessing_consent_event WHERE office_id = :office AND"
                + " purpose_code = :purpose ORDER BY id DESC LIMIT 1")
        .param("office", officeId)
        .param("purpose", purposeCode)
        .query(this::map)
        .optional();
  }

  /** 동의와 철회 각각의 마지막 증거만 읽는다. 시각이 같아도 원장 순서를 따른다. */
  public List<Event> lastByType(long officeId, String purpose) {
    return jdbcClient
        .sql(
            "SELECT DISTINCT ON (event_type) "
                + COLUMNS
                + " FROM office_subprocessing_consent_event WHERE office_id = :office"
                + " AND purpose_code = :purpose ORDER BY event_type, id DESC")
        .param("office", officeId)
        .param("purpose", purpose)
        .query(this::map)
        .list();
  }

  public List<Event> history(Long officeId, int limit) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM office_subprocessing_consent_event WHERE office_id = :office ORDER BY"
                + " id DESC LIMIT :limit")
        .param("office", officeId)
        .param("limit", limit)
        .query(this::map)
        .list();
  }

  private Event map(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
    return new Event(
        rs.getLong("id"),
        rs.getLong("office_id"),
        rs.getString("purpose_code"),
        rs.getString("requirement_type"),
        rs.getString("event_type"),
        rs.getString("notice_version"),
        rs.getString("provider_list_version"),
        rs.getString("notice_sha256"),
        rs.getString("provider_list_sha256"),
        rs.getString("copy_version"),
        rs.getString("copy_sha256"),
        rs.getLong("recorded_by_membership_id"),
        rs.getTimestamp("recorded_at").toInstant());
  }
}
