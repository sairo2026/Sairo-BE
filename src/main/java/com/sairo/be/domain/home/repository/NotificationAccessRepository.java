package com.sairo.be.domain.home.repository;

import com.sairo.be.domain.home.entity.NotificationTargetType;
import com.sairo.be.global.port.AssistantAssignments;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class NotificationAccessRepository {

  public enum Access {
    ALLOWED,
    OTHER_OFFICE,
    UNAVAILABLE
  }

  public record Opened(String type, String targetType, Long targetId, Access access) {}

  private static final Set<String> OWNER_ONLY =
      Set.of(
          "MEMBERSHIP_APPROVAL_NEEDED",
          "TRIAL_ENDING",
          "PLAN_CHANGED",
          "PAYMENT",
          "RETURN_SCHEDULED",
          "DELETION_SCHEDULED",
          "PRIVACY_REQUEST");

  private static final String SQL =
      """
      SELECT n.notification_type, n.target_type, n.target_id, n.office_id,
             u.account_status = 'ACTIVE' AS active, m.id AS member_id, m.office_id AS member_office,
             m.role,
             CASE n.target_type
               WHEN 'CONTRACT' THEN m.role IN ('OWNER', 'AGENT') AND EXISTS (
                 SELECT FROM contract c WHERE c.id = n.target_id AND c.office_id = m.office_id)
               WHEN 'CUSTOMER' THEN EXISTS (
                 SELECT FROM customer c WHERE c.id = n.target_id AND c.office_id = m.office_id
                    AND c.deleted_at IS NULL)
               WHEN 'PROPERTY' THEN EXISTS (
                 SELECT FROM property p WHERE p.id = n.target_id AND p.office_id = m.office_id
                    AND p.deleted_at IS NULL)
               WHEN 'VISIT_COORDINATION' THEN EXISTS (
                 SELECT FROM visit_coordination v WHERE v.id = n.target_id
                    AND v.office_id = m.office_id
                    AND (m.role <> 'DEPUTY' OR v.manager_membership_id = m.id))
               WHEN 'OFFICE_REGISTRATION' THEN EXISTS (
                 SELECT FROM office_registration r WHERE r.id = n.target_id
                    AND (r.applicant_user_id = u.id
                         OR (r.resulting_office_id = m.office_id AND m.role = 'OWNER')))
               WHEN 'MEMBERSHIP' THEN EXISTS (
                 SELECT FROM office_membership o WHERE o.id = n.target_id
                    AND (o.user_id = u.id OR (o.office_id = m.office_id AND m.role = 'OWNER')))
               WHEN 'SUPPORT_TICKET' THEN EXISTS (
                 SELECT FROM support_inquiry s WHERE s.id = n.target_id
                    AND s.requester_user_id = u.id)
               WHEN 'SUBSCRIPTION' THEN m.role = 'OWNER'
               WHEN 'DATA_RETURN' THEN m.role = 'OWNER'
               ELSE true
             END AS reachable
        FROM notification n
        JOIN app_user u ON u.id = n.recipient_user_id
        LEFT JOIN office_membership m ON m.user_id = u.id AND m.status = 'APPROVED'
       WHERE n.id = :id AND n.recipient_user_id = :user
       ORDER BY (m.office_id IS NOT DISTINCT FROM n.office_id) DESC
       LIMIT 1
      """;

  private record Row(
      Opened opened,
      Long officeId,
      boolean active,
      Long memberId,
      Long memberOffice,
      String role,
      boolean reachable) {}

  private final JdbcClient jdbcClient;
  private final AssistantAssignments assignments;

  public NotificationAccessRepository(JdbcClient jdbcClient, AssistantAssignments assignments) {
    this.jdbcClient = jdbcClient;
    this.assignments = assignments;
  }

  public Optional<Opened> find(long notificationId, long userId) {
    return jdbcClient
        .sql(SQL)
        .param("id", notificationId)
        .param("user", userId)
        .query(
            (rs, i) ->
                new Row(
                    new Opened(
                        rs.getString("notification_type"),
                        rs.getString("target_type"),
                        rs.getObject("target_id", Long.class),
                        null),
                    rs.getObject("office_id", Long.class),
                    rs.getBoolean("active"),
                    rs.getObject("member_id", Long.class),
                    rs.getObject("member_office", Long.class),
                    rs.getString("role"),
                    rs.getBoolean("reachable")))
        .optional()
        .map(
            row ->
                new Opened(
                    row.opened().type(),
                    row.opened().targetType(),
                    row.opened().targetId(),
                    access(row)));
  }

  public boolean markRead(long notificationId, long userId, Instant now) {
    return jdbcClient
            .sql(
                "UPDATE notification SET updated_at = CASE WHEN read_at IS NULL THEN :now ELSE"
                    + " updated_at END, read_at = COALESCE(read_at, :now) WHERE id = :id AND"
                    + " recipient_user_id = :user")
            .param("now", Timestamp.from(now))
            .param("id", notificationId)
            .param("user", userId)
            .update()
        == 1;
  }

  private Access access(Row row) {
    Opened opened = row.opened();
    if (!row.active()) {
      return Access.UNAVAILABLE;
    }
    if (row.officeId() != null && !row.officeId().equals(row.memberOffice())) {
      return row.memberOffice() == null ? Access.UNAVAILABLE : Access.OTHER_OFFICE;
    }
    if (row.officeId() != null
        && OWNER_ONLY.contains(opened.type())
        && !"OWNER".equals(row.role())) {
      return Access.UNAVAILABLE;
    }
    if (!row.reachable()) {
      return Access.UNAVAILABLE;
    }
    boolean unassignedCustomer =
        NotificationTargetType.CUSTOMER.name().equals(opened.targetType())
            && "DEPUTY".equals(row.role())
            && !assignments.isAssignedCustomer(
                row.memberOffice(), row.memberId(), opened.targetId());
    return unassignedCustomer ? Access.UNAVAILABLE : Access.ALLOWED;
  }
}
