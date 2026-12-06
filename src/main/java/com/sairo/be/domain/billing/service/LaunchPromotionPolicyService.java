package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.service.LaunchPromotionPolicy.GeneralWindow;
import com.sairo.be.global.support.TimeRules;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Reads only independently approved revisions for future general eligibility decisions. */
@Profile("!migrate")
@Service
@Transactional(readOnly = true)
public class LaunchPromotionPolicyService {

  private final JdbcClient jdbc;
  private final Clock clock;

  public LaunchPromotionPolicyService(JdbcClient jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  public Optional<Revision> effectiveAt(Instant at) {
    return jdbc.sql(
            """
            SELECT id, action, effective_at, joined_from, joined_through, free_months, capacity,
                   public_title, public_description
              FROM billing_launch_promotion_policy_revision
             WHERE approved_at IS NOT NULL
               AND (proposed_by_operator_id IS NULL OR approved_at <= :now)
               AND CASE WHEN proposed_by_operator_id IS NULL THEN effective_at ELSE greatest(effective_at, approved_at) END <= :at
             ORDER BY CASE WHEN proposed_by_operator_id IS NULL THEN effective_at ELSE greatest(effective_at, approved_at) END DESC, id DESC LIMIT 1
            """)
        .param("now", Timestamp.from(clock.instant()))
        .param("at", Timestamp.from(at))
        .query(this::map)
        .optional();
  }

  public Optional<Revision> nextApprovedAt(Instant at) {
    return jdbc.sql(
            """
            SELECT id, action, effective_at, joined_from, joined_through, free_months, capacity,
                   public_title, public_description
              FROM billing_launch_promotion_policy_revision
             WHERE approved_at IS NOT NULL
               AND (proposed_by_operator_id IS NULL OR approved_at <= :now)
               AND CASE WHEN proposed_by_operator_id IS NULL THEN effective_at ELSE greatest(effective_at, approved_at) END > :at
               AND action IN ('SCHEDULE', 'RESUME', 'EXTEND')
             ORDER BY CASE WHEN proposed_by_operator_id IS NULL THEN effective_at ELSE greatest(effective_at, approved_at) END, id LIMIT 1
            """)
        .param("now", Timestamp.from(clock.instant()))
        .param("at", Timestamp.from(at))
        .query(this::map)
        .optional();
  }

  public PolicySummary publicSummary() {
    Instant now = clock.instant();
    Optional<Revision> current = effectiveAt(now);
    if (current.isPresent()) {
      Revision revision = current.get();
      if (revision.isActive() && TimeRules.displayDate(now).isAfter(revision.joinedThrough())) {
        PolicySummary upcoming = scheduledOrUnplanned(now);
        return upcoming.status() == PublicStatus.SCHEDULED
            ? upcoming
            : summaryOf(PublicStatus.ENDED, revision);
      }
      return summaryOf(
          revision.isActive()
              ? PublicStatus.ACTIVE
              : revision.action() == Action.PAUSE ? PublicStatus.PAUSED : PublicStatus.ENDED,
          revision);
    }
    return scheduledOrUnplanned(now);
  }

  private PolicySummary scheduledOrUnplanned(Instant now) {
    return nextApprovedAt(now)
        .map(revision -> summaryOf(PublicStatus.SCHEDULED, revision))
        .orElse(
            new PolicySummary(
                PublicStatus.NOT_SCHEDULED,
                null,
                null,
                "Asia/Seoul",
                null,
                null,
                null,
                null,
                null,
                null));
  }

  private PolicySummary summaryOf(PublicStatus status, Revision revision) {
    return new PolicySummary(
        status,
        revision.joinedFrom(),
        revision.joinedThrough(),
        "Asia/Seoul",
        revision.freeMonths(),
        revision.effectiveAt(),
        revision.publicTitle(),
        revision.publicDescription(),
        remainingCapacity(revision),
        null);
  }

  public Integer remainingCapacity(Revision revision) {
    if (revision.capacity() == null) {
      return null;
    }
    long used =
        jdbc.sql(
                "SELECT count(*) FROM billing_launch_promotion_enrollment WHERE policy_revision_id"
                    + " = :id AND offer = 'GENERAL'")
            .param("id", revision.id())
            .query(Long.class)
            .single();
    return (int) Math.max(0, revision.capacity() - used);
  }

  public GeneralWindow publishedGeneralWindow() {
    PolicySummary summary = publicSummary();
    if (summary.status() != PublicStatus.ACTIVE && summary.status() != PublicStatus.SCHEDULED) {
      return null;
    }
    return new GeneralWindow(
        summary.joinedFrom(),
        summary.joinedThrough(),
        summary.timeZone(),
        summary.freeCalendarMonths());
  }

  private Revision map(ResultSet rs, int row) throws SQLException {
    return new Revision(
        rs.getLong("id"),
        Action.valueOf(rs.getString("action")),
        rs.getTimestamp("effective_at").toInstant(),
        rs.getDate("joined_from").toLocalDate(),
        rs.getDate("joined_through").toLocalDate(),
        rs.getInt("free_months"),
        rs.getObject("capacity", Integer.class),
        rs.getString("public_title"),
        rs.getString("public_description"));
  }

  public enum Action {
    SCHEDULE,
    PAUSE,
    RESUME,
    END,
    EXTEND
  }

  public enum PublicStatus {
    ACTIVE,
    SCHEDULED,
    PAUSED,
    ENDED,
    NOT_SCHEDULED
  }

  public record Revision(
      long id,
      Action action,
      Instant effectiveAt,
      LocalDate joinedFrom,
      LocalDate joinedThrough,
      int freeMonths,
      Integer capacity,
      String publicTitle,
      String publicDescription) {
    public boolean isActive() {
      return action == Action.SCHEDULE || action == Action.RESUME || action == Action.EXTEND;
    }

    public GeneralWindow window() {
      return new GeneralWindow(joinedFrom, joinedThrough, "Asia/Seoul", freeMonths);
    }
  }

  public record PolicySummary(
      PublicStatus status,
      LocalDate joinedFrom,
      LocalDate joinedThrough,
      String timeZone,
      Integer freeCalendarMonths,
      Instant effectiveAt,
      String title,
      String description,
      Integer remainingCapacity,
      @com.fasterxml.jackson.annotation.JsonInclude(
              com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
          LaunchOfferService.PaidPromotion launchPaidPromotion) {

    /** 공개 출시 유료 프로모션 요약을 덧붙인다. 기존 필드는 그대로 둔다. */
    public PolicySummary withLaunchPaidPromotion(LaunchOfferService.PaidPromotion promotion) {
      return new PolicySummary(
          status,
          joinedFrom,
          joinedThrough,
          timeZone,
          freeCalendarMonths,
          effectiveAt,
          title,
          description,
          remainingCapacity,
          promotion);
    }
  }
}
