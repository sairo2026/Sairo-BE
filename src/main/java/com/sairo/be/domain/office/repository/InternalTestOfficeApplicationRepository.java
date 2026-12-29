package com.sairo.be.domain.office.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class InternalTestOfficeApplicationRepository {

  public record Application(
      long id,
      long applicantUserId,
      Long staffUserId,
      String officeName,
      Instant expiresAt,
      Instant submittedAt,
      String decision,
      Long officeId) {}

  private final JdbcClient jdbc;

  public InternalTestOfficeApplicationRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<Application> findForApplicant(long userId, boolean lock) {
    return jdbc.sql(
            """
            SELECT id, applicant_user_id, staff_user_id, office_name, expires_at,
                   submitted_at, decision, office_id
              FROM internal_test_office_application WHERE applicant_user_id = :user
            """
                + (lock ? " FOR UPDATE" : ""))
        .param("user", userId)
        .query(InternalTestOfficeApplicationRepository::map)
        .optional();
  }

  public Optional<Application> find(long id, boolean lock) {
    return jdbc.sql(
            """
            SELECT id, applicant_user_id, staff_user_id, office_name, expires_at,
                   submitted_at, decision, office_id
              FROM internal_test_office_application WHERE id = :id
            """
                + (lock ? " FOR UPDATE" : ""))
        .param("id", id)
        .query(InternalTestOfficeApplicationRepository::map)
        .optional();
  }

  public List<Application> pending() {
    return jdbc.sql(
            """
            SELECT id, applicant_user_id, staff_user_id, office_name, expires_at,
                   submitted_at, decision, office_id
              FROM internal_test_office_application
             WHERE submitted_at IS NOT NULL AND decision IS NULL
             ORDER BY submitted_at, id
             LIMIT 100
            """)
        .query(InternalTestOfficeApplicationRepository::map)
        .list();
  }

  public Optional<Application> findStaffAssignment(long userId) {
    return jdbc.sql(
            """
            SELECT a.id, a.applicant_user_id, a.staff_user_id, a.office_name, a.expires_at,
                   a.submitted_at, a.decision, a.office_id
              FROM internal_test_office_application a
              JOIN office o ON o.id = a.office_id
             WHERE a.staff_user_id = :user AND a.decision = 'APPROVED'
               AND o.internal_test_id IS NOT NULL AND o.closed_at IS NULL
            """)
        .param("user", userId)
        .query(InternalTestOfficeApplicationRepository::map)
        .optional();
  }

  public Optional<Long> insertInvitation(
      long operatorId,
      long applicantId,
      Long staffId,
      String officeName,
      Instant now,
      Instant expiresAt) {
    return jdbc.sql(
            """
            INSERT INTO internal_test_office_application
              (applicant_user_id, staff_user_id, office_name, invited_by_operator_id, invited_at, expires_at)
            VALUES (:applicant, :staff, :name, :operator, :now, :expiresAt)
            ON CONFLICT DO NOTHING
            RETURNING id
            """)
        .param("applicant", applicantId)
        .param("staff", staffId, java.sql.Types.BIGINT)
        .param("name", officeName)
        .param("operator", operatorId)
        .param("now", Timestamp.from(now))
        .param("expiresAt", Timestamp.from(expiresAt))
        .query(Long.class)
        .optional();
  }

  public void submit(long id, Instant now) {
    jdbc.sql("UPDATE internal_test_office_application SET submitted_at = :now WHERE id = :id")
        .param("id", id)
        .param("now", Timestamp.from(now))
        .update();
  }

  public void review(long id, long operatorId, String decision, Long officeId, Instant now) {
    jdbc.sql(
            """
            UPDATE internal_test_office_application
               SET reviewed_at = :now, reviewed_by_operator_id = :operator,
                   office_id = :office, decision = :decision
             WHERE id = :id
            """)
        .param("id", id)
        .param("operator", operatorId)
        .param("office", officeId, java.sql.Types.BIGINT)
        .param("decision", decision)
        .param("now", Timestamp.from(now))
        .update();
  }

  public void classify(long officeId, long operatorId) {
    jdbc.sql(
            """
            INSERT INTO billing_internal_test_office_event (office_id, action, operator_id, reason)
            VALUES (:office, 'CLASSIFY', :operator, 'Separate internal test office approval')
            """)
        .param("office", officeId)
        .param("operator", operatorId)
        .update();
  }

  private static Application map(ResultSet row, int index) throws SQLException {
    Timestamp submitted = row.getTimestamp("submitted_at");
    return new Application(
        row.getLong("id"),
        row.getLong("applicant_user_id"),
        row.getObject("staff_user_id", Long.class),
        row.getString("office_name"),
        row.getTimestamp("expires_at").toInstant(),
        submitted == null ? null : submitted.toInstant(),
        row.getString("decision"),
        row.getObject("office_id", Long.class));
  }
}
