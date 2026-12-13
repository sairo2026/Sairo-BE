package com.sairo.be.domain.visit.repository;

import com.sairo.be.domain.legal.repository.GuestPrivacyDeadlineSql;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class GuestPrivacyIntakeRepository {

  public record IntakeRow(
      Long officeId,
      String linkKind,
      Long linkId,
      String requestType,
      String requesterRole,
      String contactChannel,
      String contactEncrypted,
      String requestNote,
      Instant receivedAt,
      Instant internalDueAt,
      String receiptHash) {}

  public record StatusRow(
      String requestType,
      String status,
      String verificationStatus,
      String officeName,
      Instant receivedAt,
      Instant resultDueAt,
      Instant closedAt,
      String followupCode) {}

  public record AckRow(
      Long officeId,
      String linkKind,
      Long linkId,
      String termsCode,
      String termsVersion,
      Instant acknowledgedAt) {}

  public record AccessLogRow(
      String linkKind,
      Long linkId,
      Long officeId,
      Instant accessedAt,
      String ipHmac,
      String userAgentHash,
      int hmacKeyVersion,
      LocalDate purgeAfter) {}

  private final JdbcClient jdbcClient;

  public GuestPrivacyIntakeRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<Long> officeOfCoordination(Long coordinationId) {
    return jdbcClient
        .sql("SELECT office_id FROM visit_coordination WHERE id = :id")
        .param("id", coordinationId)
        .query(Long.class)
        .optional();
  }

  public Optional<Long> officeOfApproval(Long approvalId) {
    return jdbcClient
        .sql(
            "SELECT p.office_id FROM property_access_approval a"
                + " JOIN property p ON p.id = a.property_id WHERE a.id = :id")
        .param("id", approvalId)
        .query(Long.class)
        .optional();
  }

  public long insertIntake(IntakeRow row) {
    Long id =
        jdbcClient
            .sql(
                "INSERT INTO legal_guest_privacy_intake (office_id, link_kind, link_id,"
                    + " request_type, requester_role, contact_channel, contact_encrypted,"
                    + " request_note, received_at, internal_due_at, receipt_hash) VALUES"
                    + " (:officeId, :linkKind, :linkId, :requestType, :requesterRole,"
                    + " :contactChannel, :contactEncrypted, :requestNote, :receivedAt,"
                    + " :internalDueAt, :receiptHash) RETURNING id")
            .param("officeId", row.officeId())
            .param("linkKind", row.linkKind())
            .param("linkId", row.linkId())
            .param("requestType", row.requestType())
            .param("requesterRole", row.requesterRole())
            .param("contactChannel", row.contactChannel())
            .param("contactEncrypted", row.contactEncrypted())
            .param("requestNote", row.requestNote())
            .param("receivedAt", Timestamp.from(row.receivedAt()))
            .param("internalDueAt", Timestamp.from(row.internalDueAt()))
            .param("receiptHash", row.receiptHash())
            .query(Long.class)
            .single();
    return id == null ? -1 : id;
  }

  public Optional<StatusRow> statusByReceipt(String receiptHash, Instant receivedAfter) {
    return jdbcClient
        .sql(
            """
            SELECT i.request_type, %s AS result_due_at,
                   CASE WHEN p.status IN ('COMPLETED', 'REJECTED')
                        THEN 'CLOSED' ELSE i.status END AS status,
                   i.verification_status, o.name AS office_name, i.received_at,
                   CASE p.status
                       WHEN 'COMPLETED' THEN p.completed_at
                       WHEN 'REJECTED' THEN (
                           SELECT max(e.occurred_at)
                           FROM privacy_request_event e
                           WHERE e.privacy_request_id = p.id AND e.new_status = 'REJECTED'
                       )
                       ELSE i.closed_at
                   END AS closed_at,
                   CASE WHEN p.status IN ('RECEIVED','FORWARDED','WAITING_FOR_INFO','REVIEWING')
                        THEN (
                            SELECT f.action FROM guest_privacy_followup f
                             WHERE f.intake_id = i.id AND f.office_id = i.office_id
                               AND f.privacy_request_id = p.id
                               AND f.action IN ('LATE_REQUESTER','DUE_REQUESTER')
                             ORDER BY f.scheduled_at DESC, f.action ASC LIMIT 1
                        )
                   END AS followup_code
            FROM legal_guest_privacy_intake i
            JOIN office o ON o.id = i.office_id
            LEFT JOIN privacy_request p ON i.status = 'CONVERTED'
                AND p.id = i.privacy_request_id AND p.office_id = i.office_id
                AND p.handler_type = 'OFFICE'
            WHERE i.receipt_hash = :hash AND i.received_at > :receivedAfter
            """
                .formatted(GuestPrivacyDeadlineSql.PUBLIC_DUE_AT))
        .param("hash", receiptHash)
        .param("receivedAfter", Timestamp.from(receivedAfter))
        .query(
            (rs, i) ->
                new StatusRow(
                    rs.getString("request_type"),
                    rs.getString("status"),
                    rs.getString("verification_status"),
                    rs.getString("office_name"),
                    rs.getTimestamp("received_at").toInstant(),
                    rs.getTimestamp("result_due_at").toInstant(),
                    rs.getTimestamp("closed_at") == null
                        ? null
                        : rs.getTimestamp("closed_at").toInstant(),
                    rs.getString("followup_code")))
        .optional();
  }

  public void insertAck(AckRow row) {
    String linkColumn =
        switch (row.linkKind()) {
          case "CUSTOMER" -> "customer_link_id";
          case "APPROVER_PORTAL" -> "approver_profile_id";
          default -> "approver_property_link_id";
        };
    jdbcClient
        .sql(
            "INSERT INTO consent_guest_notice_ack (office_id, link_kind, "
                + linkColumn
                + ", terms_code, terms_version, action_type, acknowledged_at) VALUES (:officeId,"
                + " :linkKind, :linkId, :termsCode, :termsVersion, 'PRIVACY_INTAKE',"
                + " :acknowledgedAt)")
        .param("officeId", row.officeId())
        .param("linkKind", row.linkKind())
        .param("linkId", row.linkId())
        .param("termsCode", row.termsCode())
        .param("termsVersion", row.termsVersion())
        .param("acknowledgedAt", Timestamp.from(row.acknowledgedAt()))
        .update();
  }

  public void insertAccessLog(AccessLogRow row) {
    jdbcClient
        .sql(
            "INSERT INTO legal_public_link_access_log (accessed_at, link_kind, link_id, office_id,"
                + " action_type, http_status, ip_hmac, user_agent_hash, hmac_key_version,"
                + " purge_after) VALUES (:accessedAt, :linkKind, :linkId, :officeId,"
                + " 'PRIVACY_INTAKE', 201, :ipHmac, :userAgentHash, :hmacKeyVersion, :purgeAfter)")
        .param("accessedAt", Timestamp.from(row.accessedAt()))
        .param("linkKind", row.linkKind())
        .param("linkId", row.linkId())
        .param("officeId", row.officeId())
        .param("ipHmac", row.ipHmac())
        .param("userAgentHash", row.userAgentHash())
        .param("hmacKeyVersion", row.hmacKeyVersion())
        .param("purgeAfter", java.sql.Date.valueOf(row.purgeAfter()))
        .update();
  }
}
