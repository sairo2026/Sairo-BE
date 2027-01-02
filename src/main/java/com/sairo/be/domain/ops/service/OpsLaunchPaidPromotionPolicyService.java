package com.sairo.be.domain.ops.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService.Action;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.security.RepresentativeAuthority;
import jakarta.servlet.http.HttpSession;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 출시 유료 프로모션 정책 개정의 제안·승인·조회와 발급 현황이다. 개정은 지우거나 고치지 않고 새 개정을 승인해 바꾼다(예약 SCHEDULE, 조건 개정 REVISE, 일시
 * 중지 PAUSE, 재개 RESUME, 연장 EXTEND, 종료 END). 이미 확정한 계약은 확정 때의 조건을 그대로 쓴다.
 */
@Profile("!migrate")
@Service
public class OpsLaunchPaidPromotionPolicyService {

  private static final String TARGET_TYPE = "LAUNCH_PAID_PROMOTION_POLICY";
  private static final Pattern EVIDENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,199}");
  private static final Pattern PROGRAM = Pattern.compile("[A-Z][A-Z0-9_]{2,39}");
  private static final Set<String> PLANS = Set.of("PERSONAL", "PRO", "BUSINESS");
  private static final List<String> PLAN_ORDER = List.of("PERSONAL", "PRO", "BUSINESS");
  private static final String POINT =
      "CASE WHEN proposed_by_operator_id IS NULL THEN effective_at"
          + " ELSE greatest(effective_at, approved_at) END";

  private final JdbcClient jdbc;
  private final OperatorAccountRepository accounts;
  private final OpsAuditLogRepository audit;
  private final OperatorStepUpState stepUp;
  private final LaunchPaidPromotionPolicyService policies;
  private final LaunchPaidPromotionService promotions;
  private final RepresentativeAuthority representatives;
  private final Clock clock;

  public OpsLaunchPaidPromotionPolicyService(
      JdbcClient jdbc,
      OperatorAccountRepository accounts,
      OpsAuditLogRepository audit,
      OperatorStepUpState stepUp,
      LaunchPaidPromotionPolicyService policies,
      LaunchPaidPromotionService promotions,
      RepresentativeAuthority representatives,
      Clock clock) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.audit = audit;
    this.stepUp = stepUp;
    this.policies = policies;
    this.promotions = promotions;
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
                SELECT * FROM billing_launch_paid_promotion_policy_revision
                 WHERE approved_at IS NOT NULL OR :billing OR proposed_by_operator_id = :actor
                 ORDER BY id DESC LIMIT 100
                """)
            .param("actor", actor)
            .param("billing", billing)
            .query(this::map)
            .list();
    LaunchPaidPromotionPolicyService.Snapshot snapshot = policies.snapshot(clock.instant());
    PolicyView current =
        snapshot.revision() == null ? null : find(snapshot.revision().id()).orElse(null);
    return new PolicyList(
        policies.program(), snapshot.status(), snapshot.remainingCapacity(), current, revisions);
  }

  @Transactional(readOnly = true)
  public PolicyView read(long actor, long id) {
    requireReader(actor);
    boolean billing = accounts.isActiveWithRole(actor, OperatorRole.BILLING);
    return jdbc.sql(
            """
            SELECT * FROM billing_launch_paid_promotion_policy_revision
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
  public PolicyView propose(long actor, PolicyInput input, HttpSession session) {
    requireRole(actor, OperatorRole.OPS, session);
    PolicyInput normalized = normalize(input);
    long id =
        jdbc.sql(
                """
                INSERT INTO billing_launch_paid_promotion_policy_revision
                    (program_code, action, effective_at, application_starts_at, application_ends_at,
                     first_payment_discount_percent, free_months_after_first_payment,
                     eligible_plan_codes, capacity, first_payment_deadline_at,
                     exclude_special_targets, public_visible, public_title, public_description,
                     internal_description, evidence_reference, proposed_by_operator_id)
                VALUES (:program, :action, :effective, :starts, :ends, :discount, :freeMonths,
                        CAST(:plans AS text[]), :capacity, CAST(:deadline AS timestamptz), :excludeSpecial,
                        :publicVisible, :publicTitle, :publicDescription, :internalDescription,
                        :evidence, :actor)
                RETURNING id
                """)
            .param("program", normalized.programCode())
            .param("action", normalized.action().name())
            .param("effective", Timestamp.from(normalized.effectiveAt()))
            .param("starts", Timestamp.from(normalized.applicationStartsAt()))
            .param("ends", Timestamp.from(normalized.applicationEndsAt()))
            .param("discount", normalized.firstPaymentDiscountPercent())
            .param("freeMonths", normalized.freeMonthsAfterFirstPayment())
            .param("plans", "{" + String.join(",", normalized.eligiblePlanCodes()) + "}")
            .param("capacity", normalized.capacity(), Types.INTEGER)
            .param(
                "deadline",
                normalized.firstPaymentDeadlineAt() == null
                    ? null
                    : Timestamp.from(normalized.firstPaymentDeadlineAt()),
                Types.TIMESTAMP)
            .param("excludeSpecial", normalized.excludeSpecialTargets())
            .param("publicVisible", normalized.publicVisible())
            .param("publicTitle", normalized.publicTitle())
            .param("publicDescription", normalized.publicDescription())
            .param("internalDescription", normalized.internalDescription())
            .param("evidence", normalized.evidenceReference())
            .param("actor", actor)
            .query(Long.class)
            .single();
    audit.insert(
        actor,
        "LAUNCH_PAID_PROMOTION_POLICY_PROPOSED",
        TARGET_TYPE,
        id,
        normalized.action().name(),
        clock.instant());
    return read(actor, id);
  }

  @Transactional
  public PolicyView approve(long actor, long id, PolicyInput confirmation, HttpSession session) {
    requireRole(actor, OperatorRole.BILLING, session);
    PolicyInput normalized = normalize(confirmation);
    jdbc.sql(
            "SELECT pg_advisory_xact_lock(hashtextextended('billing:launch-paid-promotion:' ||"
                + " :program, 0))")
        .param("program", normalized.programCode())
        .query()
        .listOfRows();
    PolicyView draft =
        jdbc.sql(
                "SELECT * FROM billing_launch_paid_promotion_policy_revision WHERE id = :id FOR"
                    + " UPDATE")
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
    if (draft.status() != Status.PROPOSED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (!draft.input().equals(normalized)
        || !accounts.isActiveWithRole(draft.proposedByOperatorId(), OperatorRole.OPS)) {
      throw new BusinessException(ErrorCode.APPROVAL_INVALIDATED);
    }
    validateTransition(normalized);
    if (!representatives.permitsDecision(
        actor,
        "LAUNCH_PAID_PROMOTION_POLICY_APPROVED",
        TARGET_TYPE,
        id,
        draft.proposedByOperatorId())) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    PolicyView approved =
        jdbc.sql(
                """
                UPDATE billing_launch_paid_promotion_policy_revision
                   SET approved_by_operator_id = :actor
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
        "LAUNCH_PAID_PROMOTION_POLICY_APPROVED",
        TARGET_TYPE,
        id,
        normalized.action().name(),
        clock.instant());
    return approved;
  }

  /**
   * 첫 할인 결제 전 계약을 운영자 결정으로 철회한다(BILLING, 단계 인증, 사유 필수). 이미 철회한 계약이면 감사 기록 없이 같은 결과를 돌려준다. 철회하면 정원이
   * 돌아오고 사무소는 기존 결제 경로로 돌아간다.
   */
  @Transactional
  public ContractWithdrawal withdrawContract(
      long actor, UUID contractId, String note, HttpSession session) {
    requireRole(actor, OperatorRole.BILLING, session);
    if (contractId == null || note == null || note.isBlank() || note.strip().length() > 500) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    long officeId =
        jdbc.sql(
                "SELECT office_id FROM billing_flat_rate_contract WHERE id = :id"
                    + " AND kind = 'LAUNCH_PAID_PROMOTION'")
            .param("id", contractId)
            .query(Long.class)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    boolean created = promotions.withdrawByOperator(contractId, actor, note.strip());
    if (created) {
      audit.insert(
          actor,
          "LAUNCH_PAID_PROMOTION_CONTRACT_WITHDRAWN",
          "OFFICE",
          officeId,
          "contract=" + contractId,
          clock.instant());
    }
    Instant withdrawnAt =
        jdbc.sql(
                "SELECT withdrawn_at FROM billing_launch_paid_promotion_withdrawal"
                    + " WHERE contract_id = :id")
            .param("id", contractId)
            .query(Timestamp.class)
            .single()
            .toInstant();
    return new ContractWithdrawal(contractId, officeId, withdrawnAt, created);
  }

  /** 프로그램의 신청(확정 계약)·첫 결제·혜택 금액 현황이다. 매출(실제 결제액), 할인액, 무료 개월 정상가 합계를 따로 보여 준다. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Issuance issuance(long actor, long id) {
    PolicyView policy = read(actor, id);
    if (policy.status() != Status.APPROVED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    String program = policy.programCode();
    List<PlanIssuance> plans =
        jdbc.sql(
                """
                SELECT c.plan_code, count(*) FILTER (WHERE w.contract_id IS NULL) AS claimed,
                       count(b.contract_id) AS first_paid
                  FROM billing_launch_paid_promotion_claim cl
                  JOIN billing_flat_rate_contract c ON c.id = cl.contract_id
                  LEFT JOIN billing_launch_paid_promotion_benefit b ON b.contract_id = cl.contract_id
                  LEFT JOIN billing_launch_paid_promotion_withdrawal w ON w.contract_id = cl.contract_id
                 WHERE cl.program_code = :program AND NOT billing_internal_test_office(cl.office_id)
                 GROUP BY c.plan_code ORDER BY c.plan_code
                """)
            .param("program", program)
            .query(
                (rs, row) ->
                    new PlanIssuance(
                        rs.getString("plan_code"), rs.getLong("claimed"), rs.getLong("first_paid")))
            .list();
    Integer capacity = currentCapacity(program);
    return jdbc.sql(
            """
            SELECT count(*) FILTER (WHERE w.contract_id IS NULL) AS claimed,
                   (SELECT count(*)
                      FROM billing_launch_paid_promotion_claim held
                      LEFT JOIN billing_launch_paid_promotion_withdrawal gone
                        ON gone.contract_id = held.contract_id
                     WHERE held.program_code = :program AND gone.contract_id IS NULL) AS issued,
                   count(w.contract_id) AS withdrawn,
                   count(b.contract_id) AS first_paid,
                   count(*) FILTER (
                       WHERE b.contract_id IS NULL AND w.contract_id IS NULL AND NOT EXISTS (
                           SELECT FROM billing_invoice paid
                            WHERE paid.office_id = cl.office_id
                              AND paid.invoice_kind = 'SUBSCRIPTION'
                              AND paid.paid_at IS NOT NULL)) AS awaiting_first_payment,
                   (SELECT count(DISTINCT f.invoice_id)
                      FROM billing_launch_paid_promotion_benefit_failure f
                      JOIN billing_launch_paid_promotion_claim fc ON fc.office_id = f.office_id
                     WHERE fc.program_code = :program
                       AND NOT billing_internal_test_office(fc.office_id)
                       AND NOT EXISTS (
                           SELECT FROM refund_request late
                            WHERE late.invoice_id = f.invoice_id
                              AND late.reason_code = 'LATE_APPROVAL')
                       AND NOT EXISTS (
                           SELECT FROM billing_launch_paid_promotion_benefit fb
                            WHERE fb.office_id = f.office_id)) AS unresolved_benefit_failures,
                   COALESCE(sum(b.first_payment_amount_won), 0) AS first_payment_revenue,
                   COALESCE(sum(b.discount_amount_won), 0) AS discount_total,
                   COALESCE(sum(b.free_benefit_amount_won), 0) AS free_benefit_total,
                   COALESCE((
                       SELECT sum(i.amount) FROM billing_invoice i
                         JOIN billing_launch_paid_promotion_benefit nb ON nb.office_id = i.office_id
                         JOIN billing_launch_paid_promotion_claim ncl ON ncl.contract_id = nb.contract_id
                        WHERE ncl.program_code = :program AND i.invoice_kind = 'SUBSCRIPTION'
                          AND i.status = 'PAID' AND i.id <> nb.first_invoice_id
                          AND NOT billing_internal_test_office(i.office_id)), 0)
                       AS normal_renewal_revenue
              FROM billing_launch_paid_promotion_claim cl
              LEFT JOIN billing_launch_paid_promotion_benefit b ON b.contract_id = cl.contract_id
              LEFT JOIN billing_launch_paid_promotion_withdrawal w ON w.contract_id = cl.contract_id
             WHERE cl.program_code = :program AND NOT billing_internal_test_office(cl.office_id)
            """)
        .param("program", program)
        .query(
            (rs, row) -> {
              long claimed = rs.getLong("claimed");
              long issued = rs.getLong("issued");
              return new Issuance(
                  id,
                  program,
                  capacity,
                  capacity == null ? null : (int) Math.max(0, capacity - issued),
                  claimed,
                  rs.getLong("first_paid"),
                  rs.getLong("awaiting_first_payment"),
                  rs.getLong("first_payment_revenue"),
                  rs.getLong("discount_total"),
                  rs.getLong("free_benefit_total"),
                  rs.getLong("normal_renewal_revenue"),
                  rs.getLong("withdrawn"),
                  rs.getLong("unresolved_benefit_failures"),
                  issued - claimed,
                  plans);
            })
        .single();
  }

  private Integer currentCapacity(String program) {
    return jdbc.sql(
            """
            SELECT capacity FROM billing_launch_paid_promotion_policy_revision
             WHERE id = billing_launch_paid_promotion_effective_revision(:program, :now)
            """)
        .param("program", program)
        .param("now", Timestamp.from(clock.instant()))
        .query((rs, row) -> rs.getObject("capacity", Integer.class))
        .optional()
        .orElse(null);
  }

  private java.util.Optional<PolicyView> find(long id) {
    return jdbc.sql("SELECT * FROM billing_launch_paid_promotion_policy_revision WHERE id = :id")
        .param("id", id)
        .query(this::map)
        .optional();
  }

  private void validateTransition(PolicyInput input) {
    Instant now = clock.instant();
    Instant effective = input.effectiveAt().isAfter(now) ? input.effectiveAt() : now;
    PolicyView prior =
        jdbc.sql(
                "SELECT * FROM billing_launch_paid_promotion_policy_revision"
                    + " WHERE program_code = :program AND approved_at IS NOT NULL AND "
                    + POINT
                    + " <= :effective ORDER BY "
                    + POINT
                    + " DESC, id DESC LIMIT 1")
            .param("program", input.programCode())
            .param("effective", Timestamp.from(effective))
            .query(this::map)
            .optional()
            .orElse(null);
    if (jdbc.sql(
            """
            SELECT EXISTS (SELECT FROM billing_launch_paid_promotion_policy_revision
             WHERE program_code = :program AND approved_at IS NOT NULL AND effective_at = :effective)
            """)
        .param("program", input.programCode())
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
                  || !prior.applicationEndsAt().isAfter(effective);
          case REVISE ->
              prior != null && prior.action().isActive() && deadlineNotShortened(prior, input);
          case PAUSE -> prior != null && prior.action().isActive() && sameTerms(prior, input);
          case RESUME -> prior != null && prior.action() == Action.PAUSE && sameTerms(prior, input);
          case END -> prior != null && prior.action() != Action.END && sameTerms(prior, input);
          case EXTEND -> prior != null && prior.action().isActive() && extends_(prior, input);
        };
    if (!valid) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private static boolean sameTerms(PolicyView prior, PolicyInput input) {
    return prior.applicationStartsAt().equals(input.applicationStartsAt())
        && prior.applicationEndsAt().equals(input.applicationEndsAt())
        && prior.firstPaymentDiscountPercent() == input.firstPaymentDiscountPercent()
        && prior.freeMonthsAfterFirstPayment() == input.freeMonthsAfterFirstPayment()
        && prior.eligiblePlanCodes().equals(input.eligiblePlanCodes())
        && Objects.equals(prior.capacity(), input.capacity())
        && Objects.equals(prior.firstPaymentDeadlineAt(), input.firstPaymentDeadlineAt())
        && prior.excludeSpecialTargets() == input.excludeSpecialTargets();
  }

  /**
   * 확정 계약의 실제 첫 결제 기한은 계약 스냅샷과 지금 개정 중 늦은 쪽이다. 개정이 지금 기한보다 이르게 내리면 연장된 기한을 본 계약의 기한이 줄어드므로, 개정은 지금
   * 기한을 유지하거나 늘리기만 할 수 있다. 지금 기한이 없으면(무기한) 개정도 기한을 둘 수 없다. 한 일정(SCHEDULE) 안에서는 연장·개정만 기한을 바꾸고 둘 다
   * 줄이지 못하므로 지금 개정의 기한이 그 일정의 최대 기한이다.
   */
  private static boolean deadlineNotShortened(PolicyView prior, PolicyInput input) {
    if (prior.firstPaymentDeadlineAt() == null) {
      return input.firstPaymentDeadlineAt() == null;
    }
    return input.firstPaymentDeadlineAt() == null
        || !input.firstPaymentDeadlineAt().isBefore(prior.firstPaymentDeadlineAt());
  }

  /** 연장은 신청 마감·첫 결제 기한·정원만 늘릴 수 있고, 혜택 조건과 대상은 그대로다. 적어도 하나는 늘어야 한다. */
  private static boolean extends_(PolicyView prior, PolicyInput input) {
    boolean sameBenefit =
        prior.applicationStartsAt().equals(input.applicationStartsAt())
            && prior.firstPaymentDiscountPercent() == input.firstPaymentDiscountPercent()
            && prior.freeMonthsAfterFirstPayment() == input.freeMonthsAfterFirstPayment()
            && prior.eligiblePlanCodes().equals(input.eligiblePlanCodes())
            && prior.excludeSpecialTargets() == input.excludeSpecialTargets();
    boolean endsKept = !input.applicationEndsAt().isBefore(prior.applicationEndsAt());
    boolean deadlineKept =
        input.firstPaymentDeadlineAt() == null
            || (prior.firstPaymentDeadlineAt() != null
                && !input.firstPaymentDeadlineAt().isBefore(prior.firstPaymentDeadlineAt()));
    boolean capacityKept =
        input.capacity() == null
            || (prior.capacity() != null && input.capacity() >= prior.capacity());
    boolean changed =
        input.applicationEndsAt().isAfter(prior.applicationEndsAt())
            || !Objects.equals(prior.firstPaymentDeadlineAt(), input.firstPaymentDeadlineAt())
            || !Objects.equals(prior.capacity(), input.capacity());
    return sameBenefit && endsKept && deadlineKept && capacityKept && changed;
  }

  private PolicyInput normalize(PolicyInput input) {
    if (input == null
        || input.programCode() == null
        || !PROGRAM.matcher(input.programCode()).matches()
        || input.action() == null
        || input.effectiveAt() == null
        || input.applicationStartsAt() == null
        || input.applicationEndsAt() == null
        || !input.applicationEndsAt().isAfter(input.applicationStartsAt())
        || input.firstPaymentDiscountPercent() < 1
        || input.firstPaymentDiscountPercent() > 90
        || input.freeMonthsAfterFirstPayment() < 0
        || input.freeMonthsAfterFirstPayment() > 12
        || input.eligiblePlanCodes() == null
        || input.eligiblePlanCodes().isEmpty()
        || !PLANS.containsAll(input.eligiblePlanCodes())
        || (input.capacity() != null && (input.capacity() < 1 || input.capacity() > 100000))
        || (input.firstPaymentDeadlineAt() != null
            && input.firstPaymentDeadlineAt().isBefore(input.applicationEndsAt()))
        || input.evidenceReference() == null
        || !EVIDENCE.matcher(input.evidenceReference()).matches()
        || tooLong(input.publicTitle(), 80)
        || tooLong(input.publicDescription(), 500)
        || tooLong(input.internalDescription(), 1000)) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    // 호환되지 않는 기존 정책도 중지·종료할 수 있어야 한다. 제안과 승인 모두 다시 검증한다.
    if (input.action().isActive()
        && !promotions.supportsPolicyFreeMonths(input.freeMonthsAfterFirstPayment())) {
      throw new BusinessException(ErrorCode.UNSUPPORTED_PROMOTION_FREE_MONTHS);
    }
    return new PolicyInput(
        input.programCode(),
        input.action(),
        micros(input.effectiveAt()),
        micros(input.applicationStartsAt()),
        micros(input.applicationEndsAt()),
        input.firstPaymentDiscountPercent(),
        input.freeMonthsAfterFirstPayment(),
        PLAN_ORDER.stream().filter(input.eligiblePlanCodes()::contains).toList(),
        input.capacity(),
        input.firstPaymentDeadlineAt() == null ? null : micros(input.firstPaymentDeadlineAt()),
        input.excludeSpecialTargets(),
        input.publicVisible(),
        blankToNull(input.publicTitle()),
        blankToNull(input.publicDescription()),
        blankToNull(input.internalDescription()),
        input.evidenceReference());
  }

  private static Instant micros(Instant value) {
    return value.truncatedTo(ChronoUnit.MICROS);
  }

  private static boolean tooLong(String value, int max) {
    return value != null && (value.strip().length() > max || hasControl(value));
  }

  private static boolean hasControl(String value) {
    return value.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n');
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.strip();
  }

  private PolicyView map(ResultSet rs, int row) throws SQLException {
    Timestamp approved = rs.getTimestamp("approved_at");
    Timestamp deadline = rs.getTimestamp("first_payment_deadline_at");
    Array plans = rs.getArray("eligible_plan_codes");
    return new PolicyView(
        rs.getLong("id"),
        rs.getString("program_code"),
        Action.valueOf(rs.getString("action")),
        approved == null ? Status.PROPOSED : Status.APPROVED,
        rs.getTimestamp("effective_at").toInstant(),
        rs.getTimestamp("application_starts_at").toInstant(),
        rs.getTimestamp("application_ends_at").toInstant(),
        rs.getInt("first_payment_discount_percent"),
        rs.getInt("free_months_after_first_payment"),
        List.copyOf(Arrays.asList((String[]) plans.getArray())),
        rs.getObject("capacity", Integer.class),
        deadline == null ? null : deadline.toInstant(),
        rs.getBoolean("exclude_special_targets"),
        rs.getBoolean("public_visible"),
        rs.getString("public_title"),
        rs.getString("public_description"),
        rs.getString("internal_description"),
        rs.getString("evidence_reference"),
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

  public enum Status {
    PROPOSED,
    APPROVED
  }

  public record PolicyInput(
      String programCode,
      Action action,
      Instant effectiveAt,
      Instant applicationStartsAt,
      Instant applicationEndsAt,
      int firstPaymentDiscountPercent,
      int freeMonthsAfterFirstPayment,
      List<String> eligiblePlanCodes,
      Integer capacity,
      Instant firstPaymentDeadlineAt,
      boolean excludeSpecialTargets,
      boolean publicVisible,
      String publicTitle,
      String publicDescription,
      String internalDescription,
      String evidenceReference) {}

  public record PolicyList(
      String programCode,
      LaunchPaidPromotionPolicyService.Status currentStatus,
      Integer remainingCapacity,
      PolicyView current,
      List<PolicyView> revisions) {}

  public record PlanIssuance(String planCode, long claimed, long firstPaid) {}

  public record Issuance(
      long policyId,
      String programCode,
      Integer capacity,
      Integer remainingCapacity,
      long claimed,
      long firstPaid,
      long awaitingFirstPayment,
      long firstPaymentRevenueWon,
      long discountTotalWon,
      long freeBenefitTotalWon,
      long normalRenewalRevenueWon,
      long withdrawn,
      long unresolvedBenefitFailures,
      long internalTestClaimed,
      List<PlanIssuance> plans) {}

  public record ContractWithdrawal(
      UUID contractId, long officeId, Instant withdrawnAt, boolean newlyWithdrawn) {}

  public record PolicyView(
      long id,
      String programCode,
      Action action,
      Status status,
      Instant effectiveAt,
      Instant applicationStartsAt,
      Instant applicationEndsAt,
      int firstPaymentDiscountPercent,
      int freeMonthsAfterFirstPayment,
      List<String> eligiblePlanCodes,
      Integer capacity,
      Instant firstPaymentDeadlineAt,
      boolean excludeSpecialTargets,
      boolean publicVisible,
      String publicTitle,
      String publicDescription,
      String internalDescription,
      String evidenceReference,
      Instant proposedAt,
      Instant approvedAt,
      Long proposedByOperatorId,
      Long approvedByOperatorId) {

    @JsonIgnore
    public PolicyInput input() {
      return new PolicyInput(
          programCode,
          action,
          effectiveAt,
          applicationStartsAt,
          applicationEndsAt,
          firstPaymentDiscountPercent,
          freeMonthsAfterFirstPayment,
          eligiblePlanCodes,
          capacity,
          firstPaymentDeadlineAt,
          excludeSpecialTargets,
          publicVisible,
          publicTitle,
          publicDescription,
          internalDescription,
          evidenceReference);
    }
  }
}
