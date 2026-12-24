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
public class LegalNoticeConfirmationRepository {

  public record Confirmation(
      long id,
      String routeCode,
      String itemCode,
      String noticeVersion,
      String contentSha256,
      Long officeId,
      String confirmationKind,
      Instant confirmedAt) {}

  public record NewConfirmation(
      String routeCode,
      String itemCode,
      String noticeVersion,
      String contentSha256,
      long userId,
      Long officeId,
      Long registrationId,
      String confirmationKind,
      Instant confirmedAt) {}

  public record Seen(String routeCode, String noticeVersion) {}

  private static final String COLUMNS =
      "id, route_code, item_code, notice_version, content_sha256, office_id, confirmation_kind,"
          + " confirmed_at";

  private final JdbcClient jdbcClient;

  public LegalNoticeConfirmationRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<Long> insert(NewConfirmation row) {
    return jdbcClient
        .sql(
            "INSERT INTO legal_notice_confirmation (route_code, item_code, notice_version,"
                + " content_sha256, user_id, office_id, registration_id, confirmation_kind,"
                + " confirmed_at) VALUES (:route, :item, :version, :hash, :user, :office,"
                + " :registration, :kind, :at)"
                + " ON CONFLICT DO NOTHING RETURNING id")
        .param("route", row.routeCode())
        .param("item", row.itemCode())
        .param("version", row.noticeVersion())
        .param("hash", row.contentSha256())
        .param("user", row.userId())
        .param("office", row.officeId(), java.sql.Types.BIGINT)
        .param("registration", row.registrationId(), java.sql.Types.BIGINT)
        .param("kind", row.confirmationKind())
        .param("at", Timestamp.from(row.confirmedAt()))
        .query(Long.class)
        .optional();
  }

  public Optional<Confirmation> findById(long id) {
    return jdbcClient
        .sql("SELECT " + COLUMNS + " FROM legal_notice_confirmation WHERE id = :id")
        .param("id", id)
        .query(LegalNoticeConfirmationRepository::toConfirmation)
        .optional();
  }

  public boolean hasOfficeRegistrationConfirmation(
      long userId, long registrationId, String noticeVersion) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM legal_notice_confirmation WHERE user_id = :user AND"
                + " route_code = 'OFFICE_REGISTER' AND registration_id = :registration AND"
                + " notice_version = :version)")
        .param("user", userId)
        .param("registration", registrationId)
        .param("version", noticeVersion)
        .query(Boolean.class)
        .single();
  }

  public Optional<Confirmation> findByRegistration(long registrationId, String noticeVersion) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM legal_notice_confirmation WHERE registration_id = :registration AND"
                + " notice_version = :version")
        .param("registration", registrationId)
        .param("version", noticeVersion)
        .query(LegalNoticeConfirmationRepository::toConfirmation)
        .optional();
  }

  public Optional<Confirmation> find(
      long userId, String routeCode, String noticeVersion, Long officeId) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM legal_notice_confirmation WHERE user_id = :user AND route_code = :route"
                + " AND notice_version = :version AND COALESCE(office_id, 0) = :office")
        .param("user", userId)
        .param("route", routeCode)
        .param("version", noticeVersion)
        .param("office", officeId == null ? 0L : officeId)
        .query(LegalNoticeConfirmationRepository::toConfirmation)
        .optional();
  }

  private static Confirmation toConfirmation(java.sql.ResultSet rs, int rowNum)
      throws java.sql.SQLException {
    return new Confirmation(
        rs.getLong("id"),
        rs.getString("route_code"),
        rs.getString("item_code"),
        rs.getString("notice_version"),
        rs.getString("content_sha256"),
        rs.getObject("office_id", Long.class),
        rs.getString("confirmation_kind"),
        rs.getTimestamp("confirmed_at").toInstant());
  }

  public boolean hasAnyInScope(long userId, String routeCode, Long officeId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM legal_notice_confirmation WHERE user_id = :user AND"
                + " route_code = :route AND COALESCE(office_id, 0) = :office)")
        .param("user", userId)
        .param("route", routeCode)
        .param("office", officeId == null ? 0L : officeId)
        .query(Boolean.class)
        .single();
  }

  public boolean hasApprovalInOffice(long userId, long officeId, String noticeVersion) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM legal_notice_confirmation WHERE user_id = :user AND"
                + " route_code = 'STAFF_APPROVE' AND office_id = :office AND notice_version ="
                + " :version)")
        .param("user", userId)
        .param("office", officeId)
        .param("version", noticeVersion)
        .query(Boolean.class)
        .single();
  }

  public List<Seen> seen(long userId, Long officeId) {
    String filter = officeId == null ? "" : " AND (office_id IS NULL OR office_id = :office)";
    JdbcClient.StatementSpec spec =
        jdbcClient
            .sql(
                "SELECT route_code, notice_version FROM legal_notice_confirmation WHERE user_id ="
                    + " :user"
                    + filter
                    + " ORDER BY id")
            .param("user", userId);
    if (officeId != null) {
      spec = spec.param("office", officeId);
    }
    return spec.query((rs, i) -> new Seen(rs.getString(1), rs.getString(2))).list();
  }

  public boolean isRoleChangeNoticePending(long userId, String noticeVersion) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM app_user u WHERE u.id = :user AND u.account_status ="
                + " 'ACTIVE' AND (u.phone IS NOT NULL OR u.phone_verified_at IS NOT NULL)) AND"
                + " NOT EXISTS (SELECT 1 FROM legal_notice_confirmation c WHERE c.user_id = :user"
                + " AND (c.route_code = 'SIGNUP' OR (c.route_code = 'EXISTING_USER_NOTICE' AND"
                + " c.notice_version = :version)))")
        .param("user", userId)
        .param("version", noticeVersion)
        .query(Boolean.class)
        .single();
  }

  public boolean hasMembershipRow(long userId, long officeId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM office_membership WHERE user_id = :user AND office_id ="
                + " :office)")
        .param("user", userId)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }
}
