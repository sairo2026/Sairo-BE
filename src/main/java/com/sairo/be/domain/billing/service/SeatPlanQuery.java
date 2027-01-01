package com.sairo.be.domain.billing.service;

import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
@Transactional(readOnly = true)
public class SeatPlanQuery {

  public record Offer(
      String code,
      String displayName,
      Integer memberLimit,
      Long monthlyAmountWon,
      boolean availableForPurchase) {}

  public record Capacity(
      String contractStatus,
      String planCode,
      long occupiedSeats,
      Integer memberLimit,
      Long remainingSeats,
      Long monthlyAmountWon,
      OffsetDateTime activatedAt,
      OffsetDateTime expiresAt) {}

  private final JdbcClient jdbc;

  public SeatPlanQuery(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public List<Offer> offers() {
    return jdbc.sql(
            """
            SELECT code, display_name, member_limit, monthly_amount_won
            FROM billing_seat_plan ORDER BY member_limit NULLS LAST
            """)
        .query(
            (row, rowNumber) ->
                new Offer(
                    row.getString("code"),
                    row.getString("display_name"),
                    row.getObject("member_limit", Integer.class),
                    row.getObject("monthly_amount_won", Long.class),
                    false))
        .list();
  }

  public Capacity capacity(long officeId) {
    return jdbc.sql(
            """
            SELECT usage.occupied, term.plan_code, term.member_limit, term.monthly_amount_won,
                   term.activated_at, term.expires_at,
                   CASE WHEN term.office_id IS NULL THEN 'LEGACY'
                        WHEN term.expires_at <= statement_timestamp() THEN 'EXPIRED' ELSE 'ACTIVE' END AS state
            FROM (SELECT billing_count_office_seats(:office) AS occupied) usage
            LEFT JOIN LATERAL (
                -- Match billing_validate_office_seats. An explicit seat term, even an expired
                -- one, takes precedence. A paid contract reserves seats from confirmation.
                (SELECT office_id, plan_code, member_limit, monthly_amount_won, activated_at,
                        expires_at, 0 AS precedence
                   FROM billing_office_seat_term
                  WHERE office_id = :office ORDER BY revision DESC LIMIT 1)
                UNION ALL
                (SELECT c.office_id, c.plan_code, c.member_limit, c.monthly_amount_won,
                        c.confirmed_at, CASE WHEN s.status = 'ENDED' THEN s.ended_at END, 1
                   FROM billing_flat_rate_contract c
                   JOIN subscription s ON s.office_id = c.office_id
                  WHERE c.office_id = :office
                    AND c.kind IN ('GENERAL_FIRST_PAID', 'LAUNCH_PAID_PROMOTION')
                    AND NOT billing_launch_paid_promotion_withdrawn(c.id)
                    AND NOT billing_launch_paid_promotion_refund_closed(c.id)
                  ORDER BY c.member_limit, c.id LIMIT 1)
                ORDER BY precedence LIMIT 1
            ) term ON true
            """)
        .param("office", officeId)
        .query(
            (row, rowNumber) -> {
              long occupied = row.getLong("occupied");
              Integer limit = row.getObject("member_limit", Integer.class);
              String state = row.getString("state");
              Long remaining =
                  limit == null
                      ? null
                      : "EXPIRED".equals(state) ? 0L : Math.max(0L, limit - occupied);
              return new Capacity(
                  state,
                  row.getString("plan_code"),
                  occupied,
                  limit,
                  remaining,
                  row.getObject("monthly_amount_won", Long.class),
                  row.getObject("activated_at", OffsetDateTime.class),
                  row.getObject("expires_at", OffsetDateTime.class));
            })
        .single();
  }
}
