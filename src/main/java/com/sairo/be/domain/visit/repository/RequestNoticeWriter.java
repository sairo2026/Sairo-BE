package com.sairo.be.domain.visit.repository;

import com.sairo.be.domain.visit.entity.RequestNoticeType;
import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class RequestNoticeWriter {

  private static final String ACTIVE_MEMBER =
      "(SELECT m.id FROM office_membership m JOIN app_user u ON u.id = m.user_id WHERE m.id = %s"
          + " AND m.status = 'APPROVED' AND u.account_status = 'ACTIVE')";
  private static final String ACTIVE_OWNER =
      "(SELECT m.id FROM office_membership m JOIN app_user u ON u.id = m.user_id WHERE"
          + " m.office_id = vc.office_id AND m.role = 'OWNER' AND m.status = 'APPROVED' AND"
          + " u.account_status = 'ACTIVE' ORDER BY m.id LIMIT 1)";
  private static final String TARGET =
      "SELECT r.id AS request_id, coalesce("
          + ACTIVE_MEMBER.formatted(
              "CASE WHEN vc.manager_changed_at >= r.submitted_at THEN vc.manager_membership_id"
                  + " ELSE r.applicant_membership_id END")
          + ", "
          + ACTIVE_MEMBER.formatted("vc.manager_membership_id")
          + ", "
          + ACTIVE_OWNER
          + ", r.applicant_membership_id) AS recipient_id FROM visit_request r JOIN"
          + " visit_coordination vc ON vc.id = r.coordination_id WHERE r.id = :request";

  private final JdbcClient jdbcClient;

  public RequestNoticeWriter(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public void record(Long requestId, RequestNoticeType type, Instant at) {
    jdbcClient
        .sql(
            "INSERT INTO visit_request_notice (request_id, recipient_membership_id, notice_type,"
                + " created_at) SELECT x.request_id, x.recipient_id, :type, :at FROM ("
                + TARGET
                + ") x")
        .param("request", requestId)
        .param("type", type.name())
        .param("at", Timestamp.from(at))
        .update();
  }

  public void recordConditionChange(Long requestId) {
    jdbcClient
        .sql(
            "INSERT INTO visit_request_notice (request_id, recipient_membership_id, notice_type)"
                + " SELECT x.request_id, x.recipient_id, 'CONDITION_CHANGE_IMPACT' FROM ("
                + TARGET
                + ") x WHERE NOT EXISTS (SELECT 1 FROM visit_request_notice n WHERE n.request_id ="
                + " x.request_id AND n.recipient_membership_id = x.recipient_id AND n.notice_type ="
                + " 'CONDITION_CHANGE_IMPACT' AND n.read_at IS NULL)")
        .param("request", requestId)
        .update();
  }
}
