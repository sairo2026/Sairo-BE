package com.sairo.be.domain.billing.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;

public class RevokedOfficeSettlements {

  private static final Duration SETTLE_WITHIN = Duration.ofMinutes(15);

  private static final String REVOKED =
      """
      SELECT s.office_id, s.id AS subscription_id, r.revoked_at, s.suspended_at,
             s.status = 'SUSPENDED' AS suspended,
             EXISTS (SELECT 1 FROM billing_invoice i
                      WHERE i.subscription_id = s.id
                        AND i.status IN ('PROCESSING', 'VERIFYING')) AS in_progress,
             EXISTS (SELECT 1 FROM subscription_cancellation c
                      WHERE c.subscription_id = s.id AND c.revoked_at IS NULL) AS cancelling,
             EXISTS (SELECT 1 FROM billing_invoice i
                      WHERE i.subscription_id = s.id AND i.invoice_kind = 'SUBSCRIPTION'
                        AND i.paid_at IS NOT NULL
                        AND (CASE WHEN i.service_period_end IS NOT NULL THEN i.paid_at
                              ELSE i.billing_period_start END) > r.revoked_at) AS paid_after,
             EXISTS (SELECT 1 FROM billing_flat_rate_contract c
                      WHERE c.office_id = s.office_id AND c.kind = 'LAUNCH_PAID_PROMOTION'
                        AND NOT billing_launch_paid_promotion_withdrawn(c.id)
                        AND NOT billing_launch_paid_promotion_refund_closed(c.id)
                        AND NOT billing_flat_rate_contract_ended(c.id)) AS promotion,
             EXISTS (SELECT 1 FROM billing_invoice i
                      WHERE i.subscription_id = s.id AND i.invoice_kind = 'SUBSCRIPTION'
                        AND i.status IN ('PAID', 'PARTIALLY_REFUNDED')
                        AND (CASE WHEN i.service_period_end IS NOT NULL THEN i.paid_at
                              ELSE i.billing_period_start END) <= r.revoked_at
                        AND COALESCE(i.service_period_end, i.billing_period_end) > r.revoked_at
                        AND NOT EXISTS (
                            SELECT 1 FROM refund_request f
                             WHERE f.invoice_id = i.id
                               AND f.reason_code = 'AUTH_SUSPENSION')) AS refund_due
        FROM subscription s
        JOIN office_registration r ON r.resulting_office_id = s.office_id
       WHERE r.status = 'REVOKED' AND s.status <> 'ENDED'
         AND NOT billing_internal_test_office(s.office_id)
      """;

  private final JdbcClient jdbcClient;
  private final HeldChargeOrders heldOrders;

  public RevokedOfficeSettlements(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
    this.heldOrders = new HeldChargeOrders(jdbcClient);
  }

  public enum State {
    SUSPENDED,
    PAYMENT_UNCONFIRMED,
    CANCELLATION_SCHEDULED,
    PAID_AFTER_REVOCATION,
    PROMOTION_REFUND_DUE,
    PROMOTION_KEPT,
    SUSPENSION_DUE
  }

  public record RevokedOffice(
      long officeId,
      long subscriptionId,
      Instant revokedAt,
      Instant suspendedAt,
      boolean cancelling,
      boolean promotion,
      State state) {

    public boolean automaticallySuspended() {
      return !cancelling && !promotion && state != State.PAID_AFTER_REVOCATION;
    }

    public boolean settles() {
      return state == State.SUSPENSION_DUE || state == State.PROMOTION_REFUND_DUE;
    }

    public Optional<String> decisionNeeded(Instant now, Duration window) {
      return switch (state) {
        case SUSPENDED ->
            now.isBefore(suspendedAt.plus(window))
                ? Optional.empty()
                : Optional.of("인증 취소 뒤 30일이 지났지만 구독을 자동으로 끝내지 않음. 종료나 재개를 정해야 함");
        case PAYMENT_UNCONFIRMED ->
            Optional.of("결과를 모르거나 보류 중인 결제가 있어 구독 정지와 환불 접수를 미룸. 결제를 먼저 확인해야 함");
        case CANCELLATION_SCHEDULED ->
            Optional.of("해지를 예약한 사무소라 구독 정지와 환불 접수를 하지 않음. 환불 여부를 정해야 함");
        case PAID_AFTER_REVOCATION ->
            Optional.of("인증 취소 뒤에 시작한 이용 기간이 결제돼 구독 정지와 환불 접수를 하지 않음. 이 결제의 처리를 정해야 함");
        case PROMOTION_KEPT -> Optional.empty();
        case SUSPENSION_DUE, PROMOTION_REFUND_DUE ->
            now.isBefore(revokedAt.plus(SETTLE_WITHIN))
                ? Optional.empty()
                : Optional.of("인증 취소에 따른 구독 정지나 환불 접수가 끝나지 않음. 오류 로그를 확인해야 함");
      };
    }
  }

  public List<RevokedOffice> all() {
    return jdbcClient
        .sql(REVOKED + " ORDER BY s.office_id")
        .query((row, n) -> map(row))
        .list()
        .stream()
        .map(this::withHeldPayment)
        .toList();
  }

  public Optional<RevokedOffice> find(long officeId) {
    return jdbcClient
        .sql(REVOKED + " AND s.office_id = :office")
        .param("office", officeId)
        .query((row, n) -> map(row))
        .optional()
        .map(this::withHeldPayment);
  }

  public boolean isRevoked(long officeId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM office_registration
                 WHERE resulting_office_id = :office AND status = 'REVOKED')
               AND NOT billing_internal_test_office(:office)
            """)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public boolean cardPredatesResumption(long officeId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM subscription s
                  JOIN office_registration r ON r.resulting_office_id = s.office_id
                  JOIN office_registration_status_history h
                    ON h.registration_id = r.id AND h.from_status = 'REVOKED'
                   AND h.to_status = 'APPROVED' AND h.created_at = s.pre_payment_since
                  JOIN billing_customer c ON c.office_id = s.office_id
                 WHERE s.office_id = :office AND c.billing_key_registered_at <= h.created_at)
            """)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public boolean restartsAfterReapproval(long officeId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM subscription s
                  JOIN office_registration r ON r.resulting_office_id = s.office_id
                  JOIN LATERAL (
                       SELECT a.id, a.created_at FROM office_registration_status_history a
                        WHERE a.registration_id = r.id AND a.from_status = 'REVOKED'
                          AND a.to_status = 'APPROVED'
                        ORDER BY a.id DESC LIMIT 1) h ON TRUE
                 WHERE s.office_id = :office
                   AND ((s.status = 'PRE_PAYMENT' AND s.pre_payment_since = h.created_at)
                        OR (s.status = 'TRIAL' AND EXISTS (
                            SELECT 1 FROM subscription_purchase_consent c
                             WHERE c.id = (SELECT max(x.id) FROM subscription_purchase_consent x
                                            WHERE x.subscription_id = s.id)
                               AND NOT c.agreed AND c.recorded_at <= h.created_at
                               AND c.recorded_at >= (
                                   SELECT max(v.created_at)
                                     FROM office_registration_status_history v
                                    WHERE v.registration_id = r.id AND v.to_status = 'REVOKED'
                                      AND v.id < h.id)))))
            """)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  private RevokedOffice withHeldPayment(RevokedOffice office) {
    if (office.state() == State.SUSPENDED || !heldOrders.onSubscription(office.subscriptionId())) {
      return office;
    }
    return new RevokedOffice(
        office.officeId(),
        office.subscriptionId(),
        office.revokedAt(),
        office.suspendedAt(),
        office.cancelling(),
        office.promotion(),
        State.PAYMENT_UNCONFIRMED);
  }

  private static RevokedOffice map(ResultSet row) throws SQLException {
    Timestamp suspendedAt = row.getTimestamp("suspended_at");
    return new RevokedOffice(
        row.getLong("office_id"),
        row.getLong("subscription_id"),
        row.getTimestamp("revoked_at").toInstant(),
        suspendedAt == null ? null : suspendedAt.toInstant(),
        row.getBoolean("cancelling"),
        row.getBoolean("promotion"),
        state(row));
  }

  private static State state(ResultSet row) throws SQLException {
    if (row.getBoolean("suspended")) {
      return State.SUSPENDED;
    }
    if (row.getBoolean("in_progress")) {
      return State.PAYMENT_UNCONFIRMED;
    }
    if (row.getBoolean("cancelling")) {
      return State.CANCELLATION_SCHEDULED;
    }
    if (row.getBoolean("paid_after")) {
      return State.PAID_AFTER_REVOCATION;
    }
    if (row.getBoolean("promotion")) {
      return row.getBoolean("refund_due") ? State.PROMOTION_REFUND_DUE : State.PROMOTION_KEPT;
    }
    return State.SUSPENSION_DUE;
  }
}
