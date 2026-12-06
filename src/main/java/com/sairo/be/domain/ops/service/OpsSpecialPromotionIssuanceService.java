package com.sairo.be.domain.ops.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.security.RepresentativeAuthority;
import jakarta.servlet.http.HttpSession;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 특별 무료 혜택(인터뷰·발굴) 신규 대상 제안의 일시 중지·재개 개정이다. 중지는 새 대상 제안만 막고 이미 제안·승인된 대상과 기록된 혜택은 바꾸지 않는다. */
@Profile("!migrate")
@Service
public class OpsSpecialPromotionIssuanceService {

  public static final String PROGRAM = "SPECIAL_FREE";
  private static final String TARGET_TYPE = "PROMOTION_ISSUANCE_REVISION";
  private static final Pattern EVIDENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,199}");

  private final JdbcClient jdbc;
  private final OperatorAccountRepository accounts;
  private final OpsAuditLogRepository audit;
  private final OperatorStepUpState stepUp;
  private final RepresentativeAuthority representatives;
  private final Clock clock;

  public OpsSpecialPromotionIssuanceService(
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
  public IssuanceState state(long actor) {
    requireReader(actor);
    List<RevisionView> revisions =
        jdbc.sql(
                """
                SELECT * FROM billing_promotion_issuance_revision
                 WHERE program_code = :program ORDER BY id DESC LIMIT 100
                """)
            .param("program", PROGRAM)
            .query(this::map)
            .list();
    return new IssuanceState(PROGRAM, paused(clock.instant()), revisions);
  }

  @Transactional
  public RevisionView propose(long actor, RevisionInput input, HttpSession session) {
    requireRole(actor, OperatorRole.OPS, session);
    RevisionInput normalized = normalize(input);
    long id =
        jdbc.sql(
                """
                INSERT INTO billing_promotion_issuance_revision
                    (program_code, action, effective_at, evidence_reference, internal_description,
                     proposed_by_operator_id)
                VALUES (:program, :action, :effective, :evidence, :description, :actor)
                RETURNING id
                """)
            .param("program", PROGRAM)
            .param("action", normalized.action().name())
            .param("effective", Timestamp.from(normalized.effectiveAt()))
            .param("evidence", normalized.evidenceReference())
            .param("description", normalized.internalDescription())
            .param("actor", actor)
            .query(Long.class)
            .single();
    audit.insert(
        actor,
        "SPECIAL_PROMOTION_ISSUANCE_PROPOSED",
        TARGET_TYPE,
        id,
        normalized.action().name(),
        clock.instant());
    return find(id);
  }

  @Transactional
  public RevisionView approve(
      long actor, long id, RevisionInput confirmation, HttpSession session) {
    requireRole(actor, OperatorRole.BILLING, session);
    RevisionInput normalized = normalize(confirmation);
    jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('billing:promotion-issuance', 0))")
        .query()
        .listOfRows();
    RevisionView draft =
        jdbc.sql("SELECT * FROM billing_promotion_issuance_revision WHERE id = :id FOR UPDATE")
            .param("id", id)
            .query(this::map)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    boolean representativeDecision =
        draft.proposedByOperatorId() != null && draft.proposedByOperatorId() == actor;
    if (!PromotionApprovalRule.allowed(
        draft.proposedByOperatorId(),
        actor,
        representativeDecision && representatives.holds(actor))) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    if (draft.approvedAt() != null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (!draft.input().equals(normalized)
        || !accounts.isActiveWithRole(draft.proposedByOperatorId(), OperatorRole.OPS)) {
      throw new BusinessException(ErrorCode.APPROVAL_INVALIDATED);
    }
    Instant now = clock.instant();
    Instant effective = normalized.effectiveAt().isAfter(now) ? normalized.effectiveAt() : now;
    boolean pausedThen = paused(effective);
    if ((normalized.action() == Action.PAUSE) == pausedThen) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (!representatives.permitsDecision(
        actor,
        "SPECIAL_PROMOTION_ISSUANCE_APPROVED",
        TARGET_TYPE,
        id,
        draft.proposedByOperatorId())) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    RevisionView approved =
        jdbc.sql(
                """
                UPDATE billing_promotion_issuance_revision SET approved_by_operator_id = :actor
                 WHERE id = :id AND approved_at IS NULL
                RETURNING *
                """)
            .param("actor", actor)
            .param("id", id)
            .query(this::map)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.APPROVAL_INVALIDATED));
    audit.insert(
        actor,
        "SPECIAL_PROMOTION_ISSUANCE_APPROVED",
        TARGET_TYPE,
        id,
        normalized.action().name(),
        now);
    return approved;
  }

  private boolean paused(Instant at) {
    return jdbc.sql("SELECT billing_promotion_issuance_paused(:program, :at)")
        .param("program", PROGRAM)
        .param("at", Timestamp.from(at))
        .query(Boolean.class)
        .single();
  }

  private RevisionView find(long id) {
    return jdbc.sql("SELECT * FROM billing_promotion_issuance_revision WHERE id = :id")
        .param("id", id)
        .query(this::map)
        .single();
  }

  private static RevisionInput normalize(RevisionInput input) {
    if (input == null
        || input.action() == null
        || input.effectiveAt() == null
        || input.evidenceReference() == null
        || !EVIDENCE.matcher(input.evidenceReference()).matches()
        || (input.internalDescription() != null
            && (input.internalDescription().strip().length() > 1000
                || input
                    .internalDescription()
                    .chars()
                    .anyMatch(c -> Character.isISOControl(c) && c != '\n')))) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    String description =
        input.internalDescription() == null || input.internalDescription().isBlank()
            ? null
            : input.internalDescription().strip();
    return new RevisionInput(
        input.action(),
        input.effectiveAt().truncatedTo(ChronoUnit.MICROS),
        input.evidenceReference(),
        description);
  }

  private RevisionView map(ResultSet rs, int row) throws SQLException {
    Timestamp approved = rs.getTimestamp("approved_at");
    return new RevisionView(
        rs.getLong("id"),
        rs.getString("program_code"),
        Action.valueOf(rs.getString("action")),
        rs.getTimestamp("effective_at").toInstant(),
        rs.getString("evidence_reference"),
        rs.getString("internal_description"),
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
    if (!accounts.isActiveWithRole(actor, role)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    stepUp.require(session);
  }

  public enum Action {
    PAUSE,
    RESUME
  }

  public record RevisionInput(
      Action action, Instant effectiveAt, String evidenceReference, String internalDescription) {}

  public record IssuanceState(String programCode, boolean paused, List<RevisionView> revisions) {}

  public record RevisionView(
      long id,
      String programCode,
      Action action,
      Instant effectiveAt,
      String evidenceReference,
      String internalDescription,
      Instant proposedAt,
      Instant approvedAt,
      Long proposedByOperatorId,
      Long approvedByOperatorId) {

    @JsonIgnore
    public RevisionInput input() {
      return new RevisionInput(action, effectiveAt, evidenceReference, internalDescription);
    }
  }
}
