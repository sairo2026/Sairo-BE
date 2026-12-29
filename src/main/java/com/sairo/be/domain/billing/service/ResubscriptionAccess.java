package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.InvoiceStatus;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.service.GeneralFirstPaidAccess.Reason;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ResubscriptionAccess {

  private static final List<InvoiceStatus> UNPAID =
      List.of(InvoiceStatus.UNBILLED, InvoiceStatus.FAILED);

  private static final List<InvoiceStatus> IN_PROGRESS =
      List.of(InvoiceStatus.PROCESSING, InvoiceStatus.VERIFYING);

  private final JdbcClient jdbc;
  private final BillingContextService context;
  private final HeldChargeOrders heldOrders;
  private final BillingInvoiceRepository invoices;
  private final Set<Long> officeIds;

  public ResubscriptionAccess(
      JdbcClient jdbc,
      BillingContextService context,
      HeldChargeOrders heldOrders,
      BillingInvoiceRepository invoices,
      @Value("${sairo.billing.resubscription-office-ids:}") List<Long> officeIds) {
    this.jdbc = jdbc;
    this.context = context;
    this.heldOrders = heldOrders;
    this.invoices = invoices;
    this.officeIds = officeIds == null ? Set.of() : Set.copyOf(officeIds);
  }

  boolean openFor(long officeId) {
    return officeIds.contains(officeId) && context.generalFirstPaidOfficeOpen(officeId);
  }

  boolean replacesRetry(long officeId) {
    return openFor(officeId) && ended(officeId).filter(Ended::contracted).isPresent();
  }

  Optional<Reason> block(long officeId, Instant now) {
    Optional<Ended> found = openFor(officeId) ? ended(officeId) : Optional.empty();
    if (found.isEmpty()
        || !found.get().contracted()
        || !BillingPeriods.isInReturnPeriod(found.get().endedAt(), now)) {
      return Optional.of(Reason.SUBSCRIPTION_NOT_ELIGIBLE);
    }
    Ended ended = found.get();
    if (ended.otherBenefit()) {
      return Optional.of(Reason.OTHER_BENEFIT);
    }
    if (ended.verifying() || heldOrders.onSubscription(ended.subscriptionId())) {
      return Optional.of(Reason.PAYMENT_VERIFYING);
    }
    return ended.underReview() || (ended.freeUntil() != null && ended.freeUntil().isAfter(now))
        ? Optional.of(Reason.ELIGIBILITY_UNDER_REVIEW)
        : Optional.empty();
  }

  boolean recontracted(long officeId) {
    return openFor(officeId) && ended(officeId).filter(Ended::recontracted).isPresent();
  }

  Optional<Instant> contractableSince(long officeId, Instant now) {
    return block(officeId, now).isPresent()
        ? Optional.empty()
        : ended(officeId).filter(ended -> !ended.recontracted()).map(Ended::endedAt);
  }

  boolean payable(long officeId, Instant now) {
    return recontracted(officeId) && block(officeId, now).isEmpty();
  }

  void requirePayable(long officeId, Instant now) {
    if (!recontracted(officeId)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    block(officeId, now)
        .ifPresent(
            reason -> {
              throw new BusinessException(
                  reason == Reason.PAYMENT_VERIFYING
                      ? ErrorCode.PAYMENT_VERIFYING
                      : ErrorCode.INVALID_TRANSITION);
            });
  }

  int closeEarlierContracts(StaffPrincipal owner, long subscriptionId) {
    if (!invoices.findBySubscriptionIdAndStatusIn(subscriptionId, IN_PROGRESS).isEmpty()
        || heldOrders.onSubscription(subscriptionId)) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    List<BillingInvoice> unpaid =
        invoices.findBySubscriptionIdAndStatusIn(subscriptionId, UNPAID).stream()
            .filter(invoice -> "SUBSCRIPTION".equals(invoice.getInvoiceKind()))
            .toList();
    unpaid.forEach(BillingInvoice::markCancelled);
    invoices.saveAllAndFlush(unpaid);
    int closed =
        jdbc.sql(
                """
                INSERT INTO billing_flat_rate_contract_closure
                    (contract_id, office_id, subscription_id, subscription_ended_at,
                     closed_by_membership_id)
                SELECT c.id, c.office_id, s.id, s.ended_at, :membership
                  FROM billing_flat_rate_contract c
                  JOIN subscription s ON s.office_id = c.office_id AND s.status = 'ENDED'
                 WHERE c.office_id = :office
                   AND c.kind IN ('GENERAL_FIRST_PAID', 'LAUNCH_PAID_PROMOTION')
                   AND NOT billing_launch_paid_promotion_withdrawn(c.id)
                   AND NOT billing_flat_rate_contract_ended(c.id)
                """)
            .param("membership", owner.membershipId())
            .param("office", owner.officeId())
            .update();
    if (closed == 0) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return jdbc.sql(
            "SELECT max(contract_round) + 1 FROM billing_flat_rate_contract"
                + " WHERE office_id = :office")
        .param("office", owner.officeId())
        .query(Integer.class)
        .single();
  }

  private Optional<Ended> ended(long officeId) {
    return jdbc.sql(
            """
            SELECT s.id AS subscription_id, s.ended_at,
                   EXISTS (
                       SELECT FROM billing_flat_rate_contract c
                        WHERE c.office_id = o.id
                          AND c.kind IN ('GENERAL_FIRST_PAID', 'LAUNCH_PAID_PROMOTION')
                          AND NOT billing_launch_paid_promotion_withdrawn(c.id)) AS contracted,
                   EXISTS (
                       SELECT FROM billing_flat_rate_contract c
                        WHERE c.office_id = o.id AND c.contract_round > 1
                          AND c.confirmed_at >= s.ended_at
                          AND NOT billing_flat_rate_contract_ended(c.id)) AS recontracted,
                   EXISTS (
                       SELECT FROM billing_launch_trial_entitlement WHERE office_id = o.id)
                       OR EXISTS (SELECT FROM promotion_grant WHERE office_id = o.id)
                       OR EXISTS (
                           SELECT FROM billing_start_customer_agreement WHERE office_id = o.id)
                       OR EXISTS (SELECT FROM billing_office_seat_term WHERE office_id = o.id)
                       AS other_benefit,
                   EXISTS (
                       SELECT FROM billing_invoice i
                        WHERE i.subscription_id = s.id AND i.invoice_kind = 'SUBSCRIPTION'
                          AND i.status IN ('PROCESSING', 'VERIFYING')) AS verifying,
                   EXISTS (
                       SELECT FROM refund_request r
                        WHERE r.office_id = o.id
                          AND r.status NOT IN ('REJECTED', 'COMPLETED', 'FAILED'))
                       OR EXISTS (
                           SELECT FROM billing_reconciliation_entry e
                            WHERE e.office_id = o.id AND e.status = 'PG_ONLY'
                              AND e.resolved_at IS NULL)
                       OR EXISTS (
                           SELECT FROM office_registration r
                            WHERE r.resulting_office_id = o.id AND r.status = 'REVOKED')
                       AS under_review,
                   (SELECT max(b.free_period_ends_at)
                      FROM billing_launch_paid_promotion_benefit b
                     WHERE b.office_id = o.id
                       AND NOT billing_launch_paid_promotion_refund_closed(b.contract_id)
                       AND NOT billing_flat_rate_contract_ended(b.contract_id)) AS free_until
              FROM office o
              JOIN subscription s ON s.office_id = o.id
             WHERE o.id = :office AND o.closed_at IS NULL
               AND s.status = 'ENDED' AND s.ended_at IS NOT NULL
            """)
        .param("office", officeId)
        .query(
            (rs, row) ->
                new Ended(
                    rs.getLong("subscription_id"),
                    rs.getObject("ended_at", OffsetDateTime.class).toInstant(),
                    rs.getBoolean("contracted"),
                    rs.getBoolean("recontracted"),
                    rs.getBoolean("other_benefit"),
                    rs.getBoolean("verifying"),
                    rs.getBoolean("under_review"),
                    Optional.ofNullable(rs.getObject("free_until", OffsetDateTime.class))
                        .map(OffsetDateTime::toInstant)
                        .orElse(null)))
        .optional();
  }

  private record Ended(
      long subscriptionId,
      Instant endedAt,
      boolean contracted,
      boolean recontracted,
      boolean otherBenefit,
      boolean verifying,
      boolean underReview,
      Instant freeUntil) {}
}
