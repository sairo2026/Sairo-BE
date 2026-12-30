package com.sairo.be.domain.visit.repository;

import com.sairo.be.domain.visit.entity.RequestNoticeType;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.OfficeMembershipLock;
import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class RequestNoticeWriter {

  private static final String RECIPIENTS =
      "WITH target AS (SELECT r.id, r.applicant_membership_id AS applicant,"
          + " vc.manager_membership_id AS manager, vc.office_id FROM visit_request r JOIN"
          + " visit_coordination vc ON vc.id = r.coordination_id WHERE r.id = :request),"
          + " working AS (SELECT t.id AS request_id, m.id AS recipient_id FROM target t JOIN"
          + " office_membership m ON m.id IN (t.applicant, t.manager) JOIN app_user u ON u.id ="
          + " m.user_id WHERE m.status = 'APPROVED' AND u.account_status = 'ACTIVE'), recipient AS"
          + " (SELECT request_id, recipient_id FROM working UNION ALL SELECT t.id, coalesce((SELECT"
          + " m.id FROM office_membership m JOIN app_user u ON u.id = m.user_id WHERE m.office_id ="
          + " t.office_id AND m.role = 'OWNER' AND m.status = 'APPROVED' AND u.account_status ="
          + " 'ACTIVE' ORDER BY m.id LIMIT 1), t.applicant) FROM target t WHERE NOT EXISTS (SELECT 1"
          + " FROM working)) ";

  private final JdbcClient jdbcClient;
  private final OfficeMembershipLock officeLock;

  public RequestNoticeWriter(JdbcClient jdbcClient, OfficeMembershipLock officeLock) {
    this.jdbcClient = jdbcClient;
    this.officeLock = officeLock;
  }

  public void record(Long requestId, RequestNoticeType type, Instant at) {
    holdRecipients(requestId);
    jdbcClient
        .sql(
            RECIPIENTS
                + "INSERT INTO visit_request_notice (request_id, recipient_membership_id,"
                + " notice_type, created_at) SELECT request_id, recipient_id, :type, :at FROM"
                + " recipient")
        .param("request", requestId)
        .param("type", type.name())
        .param("at", Timestamp.from(at))
        .update();
  }

  public void recordConditionChange(Long requestId) {
    holdRecipients(requestId);
    jdbcClient
        .sql(
            RECIPIENTS
                + "INSERT INTO visit_request_notice (request_id, recipient_membership_id,"
                + " notice_type) SELECT x.request_id, x.recipient_id, 'CONDITION_CHANGE_IMPACT'"
                + " FROM recipient x WHERE NOT EXISTS (SELECT 1 FROM visit_request_notice n WHERE"
                + " n.request_id = x.request_id AND n.recipient_membership_id = x.recipient_id AND"
                + " n.notice_type = 'CONDITION_CHANGE_IMPACT' AND n.read_at IS NULL)")
        .param("request", requestId)
        .update();
  }

  private void holdRecipients(Long requestId) {
    jdbcClient
        .sql(
            "SELECT c.office_id FROM visit_request r JOIN visit_coordination c ON c.id ="
                + " r.coordination_id WHERE r.id = :request FOR NO KEY UPDATE OF c SKIP LOCKED")
        .param("request", requestId)
        .query(Long.class)
        .optional()
        .filter(officeLock::tryLockShared)
        .orElseThrow(() -> new BusinessException(ErrorCode.VERSION_CONFLICT));
  }
}
