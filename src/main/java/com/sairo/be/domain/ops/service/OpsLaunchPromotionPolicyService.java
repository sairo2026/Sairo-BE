package com.sairo.be.domain.ops.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.sairo.be.domain.billing.service.LaunchPromotionPolicyService.Action;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.security.RepresentativeAuthority;
import com.sairo.be.global.support.TimeRules;
import jakarta.servlet.http.HttpSession;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class OpsLaunchPromotionPolicyService {

  private static final String TARGET_TYPE = "LAUNCH_PROMOTION_POLICY";
  private static final Pattern EVIDENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,199}");

  private final JdbcClient jdbc;
  private final OperatorAccountRepository accounts;
  private final OpsAuditLogRepository audit;
  private final OperatorStepUpState stepUp;
  private final RepresentativeAuthority representatives;
  private final Clock clock;

  public OpsLaunchPromotionPolicyService(
      JdbcClient jdbc,
      OperatorAccountRepository accounts,
      OpsAuditLogRepository audit,
      OperatorStepUpState stepUp,
      RepresentativeAuthority representatives,
      Clock clock) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.audit = audit;
    this.stepUp = stepUp;
    this.representatives = representatives;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public PolicyList list(long actor) {
    requireReader(actor);
    boolean billing = accounts.isActiveWithRole(actor, OperatorRole.BILLING);
    List<PolicyView> revisions =
        jdbc.sql(
                """
            SELECT * FROM billing_launch_promotion_policy_revision
             WHERE approved_at IS NOT NULL OR :billing OR proposed_by_operator_id = :actor
             ORDER BY id DESC LIMIT 100
            """)
            .param("actor", actor)
            .param("billing", billing)
            .query(this::map)
            .list();
    PolicyView current =
        jdbc.sql(
                """
            SELECT * FROM billing_launch_promotion_policy_revision
             WHERE approved_at IS NOT NULL AND CASE WHEN proposed_by_operator_id IS NULL THEN effective_at ELSE greatest(effective_at, approved_at) END <= :now
             ORDER BY CASE WHEN proposed_by_operator_id IS NULL THEN effective_at ELSE greatest(effective_at, approved_at) END DESC, id DESC LIMIT 1
            """)
            .param("now", Timestamp.from(clock.instant()))
            .query(this::map)
            .optional()
            .orElse(null);
    return new PolicyList(current, revisions);
  }

  @Transactional(readOnly = true)
  public PolicyView read(long actor, long id) {
    requireReader(actor);
    boolean billing = accounts.isActiveWithRole(actor, OperatorRole.BILLING);
    return jdbc.sql(
            """
            SELECT * FROM billing_launch_promotion_policy_revision
             WHERE id = :id AND (approved_at IS NOT NULL OR :billing OR proposed_by_operator_id = :actor)
            """)
        .param("id", id)
        .param("billing", billing)
        .param("actor", actor)
        .query(this::map)
        .optional()
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  @Transactional
  public PolicyView propose(long actor, PolicyInput input) {
    // 제안은 승인 전까지 효력이 없으므로 재인증 없이 받고, 승인 단계에서 재인증한다.
    requireActiveRole(actor, OperatorRole.OPS);
    validateShape(input);
    long id =
        bind(
                jdbc.sql(
                    """
            INSERT INTO billing_launch_promotion_policy_revision
                (action, effective_at, joined_from, joined_through, free_months,
                 evidence_reference, public_title, public_description, internal_description,
                 capacity, proposed_by_operator_id)
            VALUES (:action, :effective, :from, :through, :months, :evidence, :publicTitle,
                    :publicDescription, :internalDescription, :capacity, :actor)
            RETURNING id
            """),
                input)
            .param("actor", actor)
            .query(Long.class)
            .single();
    audit.insert(actor, "LAUNCH_PROMOTION_POLICY_PROPOSED", TARGET_TYPE, id, null, clock.instant());
    return read(actor, id);
  }

  @Transactional(readOnly = true)
  public Issuance issuance(long actor, long id) {
    PolicyView policy = read(actor, id);
    if (policy.status() != Status.APPROVED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return jdbc.sql(
            """
            SELECT count(*) AS issued,
                   count(*) FILTER (
                       WHERE NOT billing_internal_test_office(e.office_id)) AS recorded,
                   count(*) FILTER (WHERE e.status = 'ACTIVATED'
                       AND NOT billing_internal_test_office(e.office_id)) AS activated,
                   count(t.office_id) FILTER (
                       WHERE NOT billing_internal_test_office(e.office_id)) AS trials
              FROM billing_launch_promotion_enrollment e
              LEFT JOIN billing_launch_trial_entitlement t ON t.office_id = e.office_id
             WHERE e.policy_revision_id = :id AND e.offer = 'GENERAL'
            """)
        .param("id", id)
        .query(
            (rs, row) -> {
              long issued = rs.getLong("issued");
              long recorded = rs.getLong("recorded");
              return new Issuance(
                  id,
                  policy.capacity(),
                  policy.capacity() == null ? null : (int) Math.max(0, policy.capacity() - issued),
                  recorded,
                  rs.getLong("activated"),
                  rs.getLong("trials"),
                  issued - recorded);
            })
        .single();
  }

  @Transactional
  public PolicyView approve(long actor, long id, PolicyInput confirmation, HttpSession session) {
    requireRole(actor, OperatorRole.BILLING, session);
    validateShape(confirmation);
    jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('billing:launch-policy', 0))")
        .query()
        .listOfRows();
    PolicyView draft =
        jdbc.sql("SELECT * FROM billing_launch_promotion_policy_revision WHERE id = :id FOR UPDATE")
            .param("id", id)
            .query(this::map)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    boolean representativeDecision =
        draft.proposedByOperatorId() != null && draft.proposedByOperatorId() == actor;
    if (draft.proposedByOperatorId() == null
        || (representativeDecision && !representatives.holds(actor))) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    if (draft.status() != Status.PROPOSED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (!draft.input().equals(confirmation)
        || !accounts.isActiveWithRole(draft.proposedByOperatorId(), OperatorRole.OPS)) {
      throw new BusinessException(ErrorCode.APPROVAL_INVALIDATED);
    }
    validateTransition(confirmation);
    if (!representatives.permitsDecision(
        actor, "LAUNCH_PROMOTION_POLICY_APPROVED", TARGET_TYPE, id, draft.proposedByOperatorId())) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    PolicyView approved =
        jdbc.sql(
                """
            UPDATE billing_launch_promotion_policy_revision
               SET approved_by_operator_id = :actor
             WHERE id = :id AND approved_at IS NULL
               AND (proposed_by_operator_id <> :actor OR :representative)
            RETURNING *
            """)
            .param("actor", actor)
            .param("representative", representativeDecision)
            .param("id", id)
            .query(this::map)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.APPROVAL_INVALIDATED));
    audit.insert(
        actor,
        "LAUNCH_PROMOTION_POLICY_APPROVED",
        TARGET_TYPE,
        id,
        confirmation.action().name(),
        clock.instant());
    return approved;
  }

  private void validateTransition(PolicyInput input) {
    Instant now = clock.instant();
    Instant effective = input.effectiveAt().isAfter(now) ? input.effectiveAt() : now;
    PolicyView prior =
        jdbc.sql(
                """
            SELECT * FROM billing_launch_promotion_policy_revision
             WHERE approved_at IS NOT NULL
               AND CASE WHEN proposed_by_operator_id IS NULL THEN effective_at ELSE greatest(effective_at, approved_at) END <= :effective
             ORDER BY CASE WHEN proposed_by_operator_id IS NULL THEN effective_at ELSE greatest(effective_at, approved_at) END DESC, id DESC LIMIT 1
            """)
            .param("effective", Timestamp.from(effective))
            .query(this::map)
            .optional()
            .orElse(null);
    if (jdbc.sql(
            """
            SELECT EXISTS (SELECT FROM billing_launch_promotion_policy_revision
             WHERE approved_at IS NOT NULL AND effective_at = :effective)
            """)
        .param("effective", Timestamp.from(input.effectiveAt()))
        .query(Boolean.class)
        .single()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    boolean valid =
        switch (input.action()) {
          case SCHEDULE ->
              prior == null
                  || prior.action() == Action.END
                  || prior.joinedThrough().isBefore(TimeRules.displayDate(effective));
          case PAUSE -> prior != null && prior.isActive() && sameTerms(prior, input);
          case RESUME -> prior != null && prior.action() == Action.PAUSE && sameTerms(prior, input);
          case END -> prior != null && prior.action() != Action.END && sameTerms(prior, input);
          case EXTEND ->
              prior != null
                  && prior.isActive()
                  && Objects.equals(prior.joinedFrom(), input.joinedFrom())
                  && prior.freeCalendarMonths() == input.freeCalendarMonths()
                  && input.joinedThrough().isAfter(prior.joinedThrough());
        };
    if (!valid) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private static boolean sameTerms(PolicyView prior, PolicyInput input) {
    return prior.joinedFrom().equals(input.joinedFrom())
        && prior.joinedThrough().equals(input.joinedThrough())
        && prior.freeCalendarMonths() == input.freeCalendarMonths();
  }

  private static void validateShape(PolicyInput input) {
    if (input == null
        || input.action() == null
        || input.effectiveAt() == null
        || input.joinedFrom() == null
        || input.joinedThrough() == null
        || input.joinedThrough().isBefore(input.joinedFrom())
        || input.freeCalendarMonths() < 1
        || input.freeCalendarMonths() > 120
        || input.evidenceReference() == null
        || !EVIDENCE.matcher(input.evidenceReference()).matches()
        || tooLong(input.publicTitle(), 80)
        || tooLong(input.publicDescription(), 500)
        || tooLong(input.internalDescription(), 1000)
        || (input.capacity() != null && (input.capacity() < 1 || input.capacity() > 100000))) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
  }

  private static boolean tooLong(String value, int max) {
    return value != null && (value.strip().length() > max || hasControl(value));
  }

  private static boolean hasControl(String value) {
    return value.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n');
  }

  private JdbcClient.StatementSpec bind(JdbcClient.StatementSpec sql, PolicyInput input) {
    return sql.param("action", input.action().name())
        .param("effective", Timestamp.from(input.effectiveAt()))
        .param("from", input.joinedFrom())
        .param("through", input.joinedThrough())
        .param("months", input.freeCalendarMonths())
        .param("evidence", input.evidenceReference())
        .param("publicTitle", blankToNull(input.publicTitle()))
        .param("publicDescription", blankToNull(input.publicDescription()))
        .param("internalDescription", blankToNull(input.internalDescription()))
        .param("capacity", input.capacity(), java.sql.Types.INTEGER);
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.strip();
  }

  private PolicyView map(ResultSet rs, int row) throws SQLException {
    Timestamp approved = rs.getTimestamp("approved_at");
    return new PolicyView(
        rs.getLong("id"),
        Action.valueOf(rs.getString("action")),
        approved == null ? Status.PROPOSED : Status.APPROVED,
        rs.getTimestamp("effective_at").toInstant(),
        rs.getDate("joined_from").toLocalDate(),
        rs.getDate("joined_through").toLocalDate(),
        rs.getInt("free_months"),
        rs.getString("evidence_reference"),
        rs.getString("public_title"),
        rs.getString("public_description"),
        rs.getString("internal_description"),
        rs.getObject("capacity", Integer.class),
        rs.getTimestamp("proposed_at").toInstant(),
        approved == null ? null : approved.toInstant(),
        rs.getObject("proposed_by_operator_id", Long.class),
        rs.getObject("approved_by_operator_id", Long.class));
  }

  private void requireReader(long actor) {
    if (!accounts.isActiveWithRole(actor, OperatorRole.OPS)
        && !accounts.isActiveWithRole(actor, OperatorRole.BILLING)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private void requireRole(long actor, OperatorRole role, HttpSession session) {
    requireActiveRole(actor, role);
    stepUp.require(session);
  }

  private void requireActiveRole(long actor, OperatorRole role) {
    if (!accounts.isActiveWithRole(actor, role)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  public enum Status {
    PROPOSED,
    APPROVED
  }

  public record PolicyInput(
      Action action,
      Instant effectiveAt,
      LocalDate joinedFrom,
      LocalDate joinedThrough,
      int freeCalendarMonths,
      String evidenceReference,
      String publicTitle,
      String publicDescription,
      String internalDescription,
      Integer capacity) {}

  public record Issuance(
      long policyId,
      Integer capacity,
      Integer remainingCapacity,
      long recorded,
      long activated,
      long trialsIssued,
      long internalTestRecorded) {}

  public record PolicyList(PolicyView current, List<PolicyView> revisions) {}

  public record PolicyView(
      long id,
      Action action,
      Status status,
      Instant effectiveAt,
      LocalDate joinedFrom,
      LocalDate joinedThrough,
      int freeCalendarMonths,
      String evidenceReference,
      String publicTitle,
      String publicDescription,
      String internalDescription,
      Integer capacity,
      Instant proposedAt,
      Instant approvedAt,
      Long proposedByOperatorId,
      Long approvedByOperatorId) {
    public PolicyInput input() {
      return new PolicyInput(
          action,
          effectiveAt,
          joinedFrom,
          joinedThrough,
          freeCalendarMonths,
          evidenceReference,
          publicTitle,
          publicDescription,
          internalDescription,
          capacity);
    }

    @JsonIgnore
    public boolean isActive() {
      return action == Action.SCHEDULE || action == Action.RESUME || action == Action.EXTEND;
    }
  }
}
