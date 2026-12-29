package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.billing.service.LaunchPromotionEnrollmentService;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.security.RepresentativeAuthority;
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
  private static final String TARGET_RECONFIRMED = "LAUNCH_PROMOTION_TARGET_RECONFIRMED";
  private static final Pattern EVIDENCE_REFERENCE =
      Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,199}");

  private final JdbcClient jdbc;
  private final OperatorAccountRepository accounts;
  private final OpsAuditLogRepository auditLog;
  private final OperatorStepUpState stepUp;
  private final RepresentativeAuthority representatives;
  private final Clock clock;

  public OpsLaunchPromotionTargetService(
      JdbcClient jdbc,
      OperatorAccountRepository accounts,
      OpsAuditLogRepository auditLog,
      OperatorStepUpState stepUp,
      RepresentativeAuthority representatives,
      Clock clock) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.auditLog = auditLog;
    this.stepUp = stepUp;
    this.representatives = representatives;
    this.clock = clock;
  }

  @Transactional
  public TargetView propose(long operatorId, TargetIdentity identity) {
    // 제안은 승인 전까지 효력이 없으므로 재인증 없이 받고, 승인 단계에서 재인증한다.
    requireActiveRole(operatorId, OperatorRole.OPS);
    JdbcClient.StatementSpec proposal =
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
            .param("actor", operatorId);
    LaunchPromotionEnrollmentService.lockIdentity(jdbc, authority(identity), license(identity));
    TargetView proposed =
        proposal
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
              FROM billing_launch_promotion_target t
             WHERE id = :id AND policy_version = :policyVersion
               AND (:canReview OR proposed_by_operator_id = :actor OR :actor =
                    (SELECT l.operator_account_id FROM ops_audit_log l
                     WHERE l.target_type = :targetType AND l.target_id = t.id AND l.action_type = :action
                     ORDER BY l.id DESC LIMIT 1))
            """)
        .param("id", targetId)
        .param("policyVersion", LaunchPromotionEnrollmentService.POLICY_VERSION)
        .param("canReview", canReview)
        .param("targetType", TARGET_TYPE)
        .param("action", TARGET_RECONFIRMED)
        .param("actor", operatorId)
        .query(this::mapView)
        .optional()
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  @Transactional
  public TargetView approve(
      long operatorId, long targetId, TargetIdentity confirmedIdentity, HttpSession session) {
    requireStepUpRole(operatorId, OperatorRole.BILLING, session);
    ApprovalState state = lockApprovalState(targetId);
    boolean representativeDecision =
        state.proposerId() == operatorId || state.currentProposerId() == operatorId;
    if (representativeDecision && !representatives.holds(operatorId)) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    if (state.approved()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (!accounts.isActiveWithRole(state.currentProposerId(), OperatorRole.OPS)) {
      throw new BusinessException(ErrorCode.APPROVAL_INVALIDATED);
    }
    if (!representatives.permitsDecision(
        operatorId,
        "LAUNCH_PROMOTION_TARGET_APPROVED",
        TARGET_TYPE,
        targetId,
        state.proposerId(),
        state.currentProposerId())) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }

    TargetView approved =
        bindIdentity(
                jdbc.sql(
                    """
                    UPDATE billing_launch_promotion_target
                       SET approved_by_operator_id = :actor
                     WHERE id = :id AND policy_version = :policyVersion AND approved_at IS NULL
                       AND (proposed_by_operator_id <> :actor OR :representative)
                       AND registration_authority = :authority AND office_license_key(real_estate_license_number) = office_license_key(:license)
                       AND offer = :offer AND evidence_reference = :evidence
                    RETURNING id, policy_version, offer, proposed_at, approved_at
                    """),
                confirmedIdentity)
            .param("id", targetId)
            .param("actor", operatorId)
            .param("representative", representativeDecision)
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

  @Transactional
  public TargetView reconfirm(long operatorId, long targetId, TargetIdentity confirmedIdentity) {
    requireActiveRole(operatorId, OperatorRole.OPS);
    ApprovalState state = lockApprovalState(targetId);
    if (state.approved()
        || accounts.isActiveWithRole(state.currentProposerId(), OperatorRole.OPS)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    TargetView proposal =
        bindIdentity(
                jdbc.sql(
                    """
                    SELECT id, policy_version, offer, proposed_at, approved_at
                      FROM billing_launch_promotion_target
                     WHERE id = :id AND policy_version = :policyVersion
                       AND registration_authority = :authority AND office_license_key(real_estate_license_number) = office_license_key(:license)
                       AND offer = :offer AND evidence_reference = :evidence
                    """),
                confirmedIdentity)
            .param("id", targetId)
            .query(this::mapView)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.APPROVAL_INVALIDATED));
    auditLog.insert(operatorId, TARGET_RECONFIRMED, TARGET_TYPE, targetId, null, clock.instant());
    return proposal;
  }

  private ApprovalState lockApprovalState(long targetId) {
    jdbc.sql(
            """
            SELECT id FROM billing_launch_promotion_target
             WHERE id = :id AND policy_version = :policyVersion FOR UPDATE
            """)
        .param("id", targetId)
        .param("policyVersion", LaunchPromotionEnrollmentService.POLICY_VERSION)
        .query(Long.class)
        .optional()
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    return jdbc.sql(
            """
            SELECT t.proposed_by_operator_id, t.approved_at IS NOT NULL AS approved,
                   COALESCE(
                     (SELECT l.operator_account_id FROM ops_audit_log l
                       WHERE l.target_type = :targetType AND l.target_id = t.id AND l.action_type = :action
                       ORDER BY l.id DESC LIMIT 1),
                     t.proposed_by_operator_id) AS current_proposer_id
              FROM billing_launch_promotion_target t
             WHERE t.id = :id AND t.policy_version = :policyVersion
            """)
        .param("id", targetId)
        .param("policyVersion", LaunchPromotionEnrollmentService.POLICY_VERSION)
        .param("targetType", TARGET_TYPE)
        .param("action", TARGET_RECONFIRMED)
        .query(
            (rs, rowNum) ->
                new ApprovalState(
                    rs.getLong("proposed_by_operator_id"),
                    rs.getLong("current_proposer_id"),
                    rs.getBoolean("approved")))
        .optional()
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private void requireStepUpRole(long operatorId, OperatorRole role, HttpSession session) {
    requireActiveRole(operatorId, role);
    stepUp.require(session);
  }

  private void requireActiveRole(long operatorId, OperatorRole role) {
    if (!accounts.isActiveWithRole(operatorId, role)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private JdbcClient.StatementSpec bindIdentity(
      JdbcClient.StatementSpec sql, TargetIdentity identity) {
    String authority = authority(identity);
    String license = license(identity);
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

  private static String authority(TargetIdentity identity) {
    return InputRules.requireText(
        "registrationAuthority", identity.registrationAuthority(), 1, 100);
  }

  private static String license(TargetIdentity identity) {
    return InputRules.requireText(
        "realEstateLicenseNumber", identity.realEstateLicenseNumber(), 1, 30);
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

  private record ApprovalState(long proposerId, long currentProposerId, boolean approved) {}
}
