package com.sairo.be.domain.billing.service;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * 출시 유료 프로모션 정책 개정을 읽는다. 회원 실행 계정이 읽을 수 있는 칸만 고르며 내부 설명은 읽지 않는다. 개정의 효력 시점은 마이그레이션이 기록한 개정이면 효력 시각,
 * 운영자 개정이면 효력 시각과 승인 시각 중 늦은 쪽이다(DB 함수와 같다).
 */
@Profile("!migrate")
@Service
public class LaunchPaidPromotionPolicyService {

  public static final String DEFAULT_PROGRAM = "LAUNCH_PAID_DEC_2026";

  static final String COLUMNS =
      """
      r.id, r.program_code, r.action, r.effective_at, r.application_starts_at,
      r.application_ends_at, r.first_payment_discount_percent, r.free_months_after_first_payment,
      r.eligible_plan_codes, r.capacity, r.first_payment_deadline_at, r.exclude_special_targets,
      r.public_visible, r.public_title, r.public_description, r.proposed_by_operator_id,
      r.approved_at
      """;

  private static final String POINT =
      "CASE WHEN r.proposed_by_operator_id IS NULL THEN r.effective_at"
          + " ELSE greatest(r.effective_at, r.approved_at) END";

  private final JdbcClient jdbc;
  private final String program;

  public LaunchPaidPromotionPolicyService(
      JdbcClient jdbc,
      @Value("${sairo.billing.launch-paid-promotion-program:" + DEFAULT_PROGRAM + "}")
          String program) {
    this.jdbc = jdbc;
    this.program = program;
  }

  public String program() {
    return program;
  }

  public Optional<Revision> effective(Instant at) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM billing_launch_paid_promotion_policy_revision r"
                + " WHERE r.id = billing_launch_paid_promotion_effective_revision(:program, :at)")
        .param("program", program)
        .param("at", Timestamp.from(at))
        .query(LaunchPaidPromotionPolicyService::map)
        .optional();
  }

  public Optional<Revision> upcoming(Instant at) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM billing_launch_paid_promotion_policy_revision r"
                + " WHERE r.program_code = :program AND r.approved_at IS NOT NULL AND "
                + POINT
                + " > :at ORDER BY "
                + POINT
                + ", r.id LIMIT 1")
        .param("program", program)
        .param("at", Timestamp.from(at))
        .query(LaunchPaidPromotionPolicyService::map)
        .optional();
  }

  public Optional<Revision> find(long id) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM billing_launch_paid_promotion_policy_revision r WHERE r.id = :id")
        .param("id", id)
        .query(LaunchPaidPromotionPolicyService::map)
        .optional();
  }

  /** 정원에 드는 신청 수다. 첫 결제 전에 철회한 신청은 세지 않는다(DB 정원 판정과 같다). */
  public long issued(String programCode) {
    return jdbc.sql(
            "SELECT count(*) FROM billing_launch_paid_promotion_claim x WHERE x.program_code = :p"
                + " AND NOT billing_launch_paid_promotion_withdrawn(x.contract_id)")
        .param("p", programCode)
        .query(Long.class)
        .single();
  }

  /** 지금 효력이 있는 개정과 그 상태다. 효력 있는 개정이 없으면 승인된 다음 개정을 예정으로 보여 준다. */
  public Snapshot snapshot(Instant now) {
    Optional<Revision> current = effective(now);
    if (current.isEmpty()) {
      return upcoming(now)
          .map(next -> new Snapshot(next, Status.SCHEDULED, remaining(next)))
          .orElse(new Snapshot(null, Status.NOT_SCHEDULED, null));
    }
    Revision revision = current.get();
    Integer remaining = remaining(revision);
    return new Snapshot(revision, status(revision, now, remaining), remaining);
  }

  private Integer remaining(Revision revision) {
    return revision.capacity() == null
        ? null
        : (int) Math.max(0, revision.capacity() - issued(revision.programCode()));
  }

  static Status status(Revision revision, Instant now, Integer remaining) {
    return switch (revision.action()) {
      case PAUSE -> Status.PAUSED;
      case END -> Status.ENDED;
      case SCHEDULE, REVISE, RESUME, EXTEND -> {
        if (now.isBefore(revision.applicationStartsAt())) {
          yield Status.SCHEDULED;
        }
        if (!now.isBefore(revision.applicationEndsAt())) {
          yield Status.CLOSED;
        }
        yield remaining != null && remaining <= 0 ? Status.FULL : Status.OPEN;
      }
    };
  }

  static Revision map(ResultSet rs, int row) throws SQLException {
    Array plans = rs.getArray("eligible_plan_codes");
    return new Revision(
        rs.getLong("id"),
        rs.getString("program_code"),
        Action.valueOf(rs.getString("action")),
        instant(rs, "effective_at"),
        instant(rs, "application_starts_at"),
        instant(rs, "application_ends_at"),
        rs.getInt("first_payment_discount_percent"),
        rs.getInt("free_months_after_first_payment"),
        List.copyOf(Arrays.asList((String[]) plans.getArray())),
        rs.getObject("capacity", Integer.class),
        instant(rs, "first_payment_deadline_at"),
        rs.getBoolean("exclude_special_targets"),
        rs.getBoolean("public_visible"),
        rs.getString("public_title"),
        rs.getString("public_description"),
        rs.getObject("proposed_by_operator_id", Long.class),
        instant(rs, "approved_at"));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }

  public enum Action {
    SCHEDULE,
    REVISE,
    PAUSE,
    RESUME,
    EXTEND,
    END;

    public boolean isActive() {
      return this == SCHEDULE || this == REVISE || this == RESUME || this == EXTEND;
    }
  }

  public enum Status {
    NOT_SCHEDULED,
    SCHEDULED,
    OPEN,
    FULL,
    PAUSED,
    CLOSED,
    ENDED
  }

  public record Snapshot(Revision revision, Status status, Integer remainingCapacity) {}

  public record Revision(
      long id,
      String programCode,
      Action action,
      Instant effectiveAt,
      Instant applicationStartsAt,
      Instant applicationEndsAt,
      int discountPercent,
      int freeMonths,
      List<String> eligiblePlanCodes,
      Integer capacity,
      Instant firstPaymentDeadlineAt,
      boolean excludeSpecialTargets,
      boolean publicVisible,
      String publicTitle,
      String publicDescription,
      Long proposedByOperatorId,
      Instant approvedAt) {

    public boolean allowsPlan(String planCode) {
      return eligiblePlanCodes.contains(planCode);
    }
  }
}
