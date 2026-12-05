package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.billing.service.LaunchPromotionEnrollmentService;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.support.InputRules;
import jakarta.servlet.http.HttpSession;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class OpsLaunchPromotionTargetService {

  private static final String TARGET_TYPE = "LAUNCH_PROMOTION_TARGET";
  private static final Pattern EVIDENCE_REFERENCE =
      Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,199}");

  private final JdbcClient jdbc;
  private final OperatorAccountRepository accounts;
  private final OpsAuditLogRepository auditLog;
  private final OperatorStepUpState stepUp;
  private final Clock clock;

  public OpsLaunchPromotionTargetService(
      JdbcClient jdbc,
      OperatorAccountRepository accounts,
      OpsAuditLogRepository auditLog,
      OperatorStepUpState stepUp,
      Clock clock) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.auditLog = auditLog;
    this.stepUp = stepUp;
    this.clock = clock;
  }

  @Transactional
  public TargetView propose(long operatorId, TargetIdentity identity, HttpSession session) {
    requireStepUpRole(operatorId, OperatorRole.OPS, session);
    TargetView proposed =
        bindIdentity(
                jdbc.sql(
                    """
                    INSERT INTO billing_launch_promotion_target
                        (policy_version, registration_authority, real_estate_license_number, offer,
                         evidence_reference, proposed_by_operator_id)
                    VALUES (:policyVersion, :authority, :license, :offer, :evidence, :actor)
                    ON CONFLICT (policy_version, registration_authority, real_estate_license_number,
                                 offer) DO NOTHING
                    RETURNING id, policy_version, offer, proposed_at, approved_at
                    """),
                identity)
            .param("actor", operatorId)
            .query(this::mapView)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    auditLog.insert(
        operatorId,
        "LAUNCH_PROMOTION_TARGET_PROPOSED",
        TARGET_TYPE,
        proposed.id(),
        null,
        clock.instant());
    return proposed;
  }

  @Transactional(readOnly = true)
  public TargetView read(long operatorId, long targetId) {
    boolean canReview = accounts.isActiveWithRole(operatorId, OperatorRole.BILLING);
    if (!canReview && !accounts.isActiveWithRole(operatorId, OperatorRole.OPS)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    return jdbc.sql(
            """
            SELECT id, policy_version, offer, proposed_at, approved_at
              FROM billing_launch_promotion_target
             WHERE id = :id AND policy_version = :policyVersion
               AND (:canReview OR proposed_by_operator_id = :actor)
            """)
        .param("id", targetId)
        .param("policyVersion", LaunchPromotionEnrollmentService.POLICY_VERSION)
        .param("canReview", canReview)
        .param("actor", operatorId)
        .query(this::mapView)
        .optional()
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  @Transactional
  public TargetView approve(
      long operatorId, long targetId, TargetIdentity confirmedIdentity, HttpSession session) {
    requireStepUpRole(operatorId, OperatorRole.BILLING, session);
    ApprovalState state =
        jdbc.sql(
                """
                SELECT proposed_by_operator_id, approved_at IS NOT NULL AS approved
                  FROM billing_launch_promotion_target
                 WHERE id = :id AND policy_version = :policyVersion
                   FOR UPDATE
                """)
            .param("id", targetId)
            .param("policyVersion", LaunchPromotionEnrollmentService.POLICY_VERSION)
            .query(
                (rs, rowNum) ->
                    new ApprovalState(
                        rs.getLong("proposed_by_operator_id"), rs.getBoolean("approved")))
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (state.proposerId() == operatorId) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    if (state.approved()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }

    TargetView approved =
        bindIdentity(
                jdbc.sql(
                    """
                    UPDATE billing_launch_promotion_target
                       SET approved_by_operator_id = :actor
                     WHERE id = :id AND policy_version = :policyVersion AND approved_at IS NULL
                       AND proposed_by_operator_id <> :actor
                       AND registration_authority = :authority AND real_estate_license_number = :license
                       AND offer = :offer AND evidence_reference = :evidence
                    RETURNING id, policy_version, offer, proposed_at, approved_at
                    """),
                confirmedIdentity)
            .param("id", targetId)
            .param("actor", operatorId)
            .query(this::mapView)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.APPROVAL_INVALIDATED));
    auditLog.insert(
        operatorId,
        "LAUNCH_PROMOTION_TARGET_APPROVED",
        TARGET_TYPE,
        approved.id(),
        null,
        clock.instant());
    return approved;
  }

  private void requireStepUpRole(long operatorId, OperatorRole role, HttpSession session) {
    if (!accounts.isActiveWithRole(operatorId, role)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    stepUp.require(session);
  }

  private JdbcClient.StatementSpec bindIdentity(
      JdbcClient.StatementSpec sql, TargetIdentity identity) {
    String authority =
        InputRules.requireText("registrationAuthority", identity.registrationAuthority(), 1, 100);
    String license =
        InputRules.requireText(
            "realEstateLicenseNumber", identity.realEstateLicenseNumber(), 1, 30);
    String evidence =
        InputRules.requireText("evidenceReference", identity.evidenceReference(), 1, 200);
    if (authority.codePoints().anyMatch(Character::isISOControl)
        || license.codePoints().anyMatch(Character::isISOControl)
        || !EVIDENCE_REFERENCE.matcher(evidence).matches()
        || identity.offer() == null) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    return sql.param("policyVersion", LaunchPromotionEnrollmentService.POLICY_VERSION)
        .param("authority", authority)
        .param("license", license)
        .param("offer", identity.offer().name())
        .param("evidence", evidence);
  }

  private TargetView mapView(ResultSet rs, int row) throws SQLException {
    Timestamp approvedAt = rs.getTimestamp("approved_at");
    return new TargetView(
        rs.getLong("id"),
        rs.getString("policy_version"),
        SpecialOffer.valueOf(rs.getString("offer")),
        approvedAt == null ? Status.PROPOSED : Status.APPROVED,
        rs.getTimestamp("proposed_at").toInstant(),
        approvedAt == null ? null : approvedAt.toInstant());
  }

  public enum SpecialOffer {
    INTERVIEW,
    OUTREACH
  }

  public enum Status {
    PROPOSED,
    APPROVED
  }

  public record TargetIdentity(
      String registrationAuthority,
      String realEstateLicenseNumber,
      SpecialOffer offer,
      String evidenceReference) {}

  public record TargetView(
      long id,
      String policyVersion,
      SpecialOffer offer,
      Status status,
      Instant proposedAt,
      Instant approvedAt) {}

  private record ApprovalState(long proposerId, boolean approved) {}
}
