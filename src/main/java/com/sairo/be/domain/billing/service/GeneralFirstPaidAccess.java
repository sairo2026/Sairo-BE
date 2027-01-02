package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.service.FlatRatePaidConversionService.Conversion;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import io.swagger.v3.oas.annotations.media.Schema;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class GeneralFirstPaidAccess {

  private final JdbcClient jdbc;
  private final BillingContextService context;
  private final BillingQueryRepository queries;
  private final TermsCatalogService terms;
  private final LaunchPaidPromotionPolicyService promotionPolicies;
  private final LaunchPromotionEnrollmentService enrollments;
  private final FlatRatePaidConversionService conversions;
  private final LiveChargingGuard guard;
  private final ResubscriptionAccess resubscriptions;

  public GeneralFirstPaidAccess(
      JdbcClient jdbc,
      BillingContextService context,
      BillingQueryRepository queries,
      TermsCatalogService terms,
      LaunchPaidPromotionPolicyService promotionPolicies,
      LaunchPromotionEnrollmentService enrollments,
      FlatRatePaidConversionService conversions,
      LiveChargingGuard guard,
      ResubscriptionAccess resubscriptions) {
    this.jdbc = jdbc;
    this.context = context;
    this.queries = queries;
    this.terms = terms;
    this.promotionPolicies = promotionPolicies;
    this.enrollments = enrollments;
    this.conversions = conversions;
    this.guard = guard;
    this.resubscriptions = resubscriptions;
  }

  boolean contractOpenFor(long officeId, boolean globallyEnabled) {
    return globallyEnabled
        || (context.generalFirstPaidOfficeOpen(officeId)
            && jdbc.sql(
                    "SELECT NOT EXISTS (SELECT FROM billing_launch_trial_entitlement"
                        + " WHERE office_id = :office)")
                .param("office", officeId)
                .query(Boolean.class)
                .single());
  }

  void requireContractable(long officeId, Instant now) {
    contractBlock(officeId, now)
        .ifPresent(
            reason -> {
              throw refused(ErrorCode.INVALID_TRANSITION, reason);
            });
  }

  void recordCandidate(long officeId) {
    boolean recorded = candidateRecorded(officeId) || enrollments.recordWithoutBenefit(officeId);
    enrollments.lockRecordedIdentity(officeId);
    if (!recorded || !databaseAccepts(officeId)) {
      throw refused(ErrorCode.INVALID_TRANSITION, Reason.ELIGIBILITY_UNDER_REVIEW);
    }
  }

  GeneralFirstPaid overview(
      StaffPrincipal owner, boolean contracted, boolean offerReady, Instant now) {
    long officeId = owner.officeId();
    if (contracted) {
      return contractedOverview(owner, now);
    }
    Optional<Reason> blocked = contractBlock(officeId, now);
    if (blocked.isPresent()) {
      return GeneralFirstPaid.blocked(blocked.get());
    }
    if (!context.generalFirstPaidOpenFor(officeId)) {
      return GeneralFirstPaid.blocked(Reason.OFFICE_NOT_OPENED);
    }
    int largestPlan = largestPublishedPlan(now);
    if (largestPlan == 0) {
      return GeneralFirstPaid.blocked(Reason.BASIS_NOT_PUBLISHED);
    }
    if (!offerReady && occupiedSeats(officeId) > largestPlan) {
      return GeneralFirstPaid.blocked(Reason.NO_PLAN_FOR_SEATS);
    }
    return GeneralFirstPaid.step(offerReady ? Reason.CONTRACT_REQUIRED : Reason.QUOTE_REQUIRED);
  }

  private GeneralFirstPaid contractedOverview(StaffPrincipal owner, Instant now) {
    long officeId = owner.officeId();
    SubscriptionStatus status = context.requireSubscription(officeId).getStatus();
    if (FlatRatePaidConversionService.paidStatus(status)) {
      return GeneralFirstPaid.blocked(Reason.ALREADY_PAID);
    }
    if (status == SubscriptionStatus.ENDED && resubscriptions.openFor(officeId)) {
      Optional<Reason> blocked = resubscriptions.block(officeId, now);
      if (blocked.isPresent()) {
        return GeneralFirstPaid.blocked(blocked.get());
      }
    } else if (status != SubscriptionStatus.PRE_PAYMENT) {
      return GeneralFirstPaid.blocked(Reason.SUBSCRIPTION_NOT_ELIGIBLE);
    }
    if (queries.hasInProgressPayment(officeId)) {
      return GeneralFirstPaid.blocked(Reason.PAYMENT_VERIFYING);
    }
    if (!context.generalFirstPaidOpenFor(officeId)) {
      return GeneralFirstPaid.blocked(Reason.OFFICE_NOT_OPENED);
    }
    Conversion conversion = conversions.status(owner);
    return switch (conversion.state()) {
      case CARD_REQUIRED -> GeneralFirstPaid.step(Reason.CARD_REQUIRED);
      case READY_FOR_CONSENT -> GeneralFirstPaid.step(Reason.CONSENT_REQUIRED);
      case CONSENTED ->
          guard.canCharge() && guard.officeAllowed(officeId)
              ? GeneralFirstPaid.ready()
              : GeneralFirstPaid.blocked(Reason.OFFICE_NOT_OPENED);
      case PAID -> GeneralFirstPaid.blocked(Reason.ALREADY_PAID);
      case FREE_PERIOD -> GeneralFirstPaid.blocked(Reason.OTHER_BENEFIT);
      case NOT_AVAILABLE -> {
        if (FlatRatePaidConversionService.ELIGIBILITY_UNDER_REVIEW.equals(
            conversion.unavailableReason())) {
          yield GeneralFirstPaid.blocked(Reason.ELIGIBILITY_UNDER_REVIEW);
        }
        yield conversion.cardReady()
            ? GeneralFirstPaid.step(Reason.CARD_REQUIRED)
            : GeneralFirstPaid.blocked(Reason.OFFICE_NOT_OPENED);
      }
    };
  }

  private Optional<Reason> contractBlock(long officeId, Instant now) {
    Optional<Facts> found = facts(officeId, now);
    if (found.isEmpty()) {
      return Optional.of(Reason.SUBSCRIPTION_NOT_ELIGIBLE);
    }
    Facts facts = found.get();
    if (FlatRatePaidConversionService.paidStatus(facts.status())) {
      return Optional.of(Reason.ALREADY_PAID);
    }
    if (context.isInternalTestOffice(officeId)) {
      return Optional.of(Reason.INTERNAL_TEST_OFFICE);
    }
    if (facts.status() == SubscriptionStatus.ENDED && resubscriptions.openFor(officeId)) {
      return resubscriptions.block(officeId, now);
    }
    if (facts.promotionContract()) {
      return Optional.of(Reason.PROMOTION_CONTRACT_ACTIVE);
    }
    if (facts.otherBenefit()) {
      return Optional.of(Reason.OTHER_BENEFIT);
    }
    if (!facts.startable()) {
      return Optional.of(Reason.SUBSCRIPTION_NOT_ELIGIBLE);
    }
    if (facts.purchaseRecord()) {
      return Optional.of(Reason.PREVIOUS_PURCHASE_RECORD);
    }
    if (!facts.recorded() && !context.generalFirstPaidOpenFor(officeId)) {
      return Optional.of(Reason.OFFICE_NOT_OPENED);
    }
    if (!facts.recorded() && !facts.verified()) {
      return Optional.of(Reason.REGISTRATION_NOT_VERIFIED);
    }
    if (promotionAvailable(officeId, now)) {
      return Optional.of(Reason.PROMOTION_AVAILABLE);
    }
    boolean cleared =
        facts.recorded()
            ? databaseAccepts(officeId)
            : !facts.specialTarget()
                && !facts.identityRecordedElsewhere()
                && enrollments.hasNoBenefit(officeId);
    return cleared ? Optional.empty() : Optional.of(Reason.ELIGIBILITY_UNDER_REVIEW);
  }

  private boolean promotionAvailable(long officeId, Instant now) {
    if (!context.launchPaidPromotionOpenFor(officeId)) {
      return false;
    }
    LaunchPaidPromotionPolicyService.Snapshot snapshot = promotionPolicies.snapshot(now);
    return snapshot.status() == LaunchPaidPromotionPolicyService.Status.OPEN
        && jdbc.sql("SELECT billing_launch_paid_promotion_office_eligible(:office, :exclude, :at)")
            .param("office", officeId)
            .param("exclude", snapshot.revision().excludeSpecialTargets())
            .param("at", Timestamp.from(now))
            .query(Boolean.class)
            .single();
  }

  private long occupiedSeats(long officeId) {
    return jdbc.sql("SELECT billing_count_office_seats(:office)")
        .param("office", officeId)
        .query(Long.class)
        .single();
  }

  private int largestPublishedPlan(Instant now) {
    return terms
        .findInForceByCode(PurchaseConsentService.PURCHASE_TERMS_CODE)
        .map(
            inForce ->
                jdbc.sql(
                        """
                        SELECT COALESCE(max(p.member_limit), 0)
                          FROM billing_flat_rate_price_version p
                          JOIN terms_catalog t
                            ON (t.terms_code, t.terms_version) = (p.terms_code, p.terms_version)
                         WHERE p.effective_at <= :now AND p.terms_version = :terms
                           AND t.content_hash = p.terms_content_hash
                           AND NOT EXISTS (
                               SELECT FROM billing_flat_rate_price_version newer
                                WHERE newer.plan_code = p.plan_code
                                  AND newer.effective_at <= :now
                                  AND (newer.effective_at, newer.revision)
                                      > (p.effective_at, p.revision))
                        """)
                    .param("now", Timestamp.from(now))
                    .param("terms", inForce.version())
                    .query(Integer.class)
                    .single())
        .orElse(0);
  }

  private boolean candidateRecorded(long officeId) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT FROM billing_launch_promotion_enrollment"
                + " WHERE office_id = :office AND policy_version = :policy"
                + " AND status = 'INELIGIBLE' AND offer = 'NONE')")
        .param("office", officeId)
        .param("policy", LaunchPromotionEnrollmentService.POLICY_VERSION)
        .query(Boolean.class)
        .single();
  }

  private boolean databaseAccepts(long officeId) {
    return jdbc.sql("SELECT billing_general_first_paid_open(:office)")
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  private Optional<Facts> facts(long officeId, Instant now) {
    return jdbc.sql(
            """
            SELECT s.status,
                   s.status = 'PRE_PAYMENT' AND s.promotion_campaign_id IS NULL
                       AND s.current_period_start IS NULL AND s.cycle_anchor_at IS NULL
                       AND s.ended_at IS NULL
                       AND (s.trial_ends_at IS NULL OR s.trial_ends_at <= :now) AS startable,
                   EXISTS (
                       SELECT FROM billing_flat_rate_contract c
                        WHERE c.office_id = o.id AND c.kind = 'LAUNCH_PAID_PROMOTION'
                          AND NOT billing_launch_paid_promotion_withdrawn(c.id)
                          AND NOT billing_launch_paid_promotion_refund_closed(c.id)
                          AND NOT billing_flat_rate_contract_ended(c.id))
                       AS promotion_contract,
                   s.status = 'TRIAL'
                       OR EXISTS (
                           SELECT FROM billing_launch_trial_entitlement WHERE office_id = o.id)
                       OR EXISTS (SELECT FROM promotion_grant WHERE office_id = o.id)
                       OR EXISTS (
                           SELECT FROM billing_start_customer_agreement WHERE office_id = o.id)
                       OR EXISTS (SELECT FROM billing_office_seat_term WHERE office_id = o.id)
                       OR EXISTS (
                           SELECT FROM billing_launch_promotion_enrollment e
                            WHERE e.offer <> 'NONE'
                              AND (e.office_id = o.id
                                   OR (e.registration_authority, e.real_estate_license_number)
                                      = (o.registration_authority, o.real_estate_license_number)))
                       AS other_benefit,
                   EXISTS (
                       SELECT FROM subscription_purchase_consent pc WHERE pc.subscription_id = s.id)
                       OR EXISTS (
                           SELECT FROM billing_invoice i
                            WHERE i.invoice_kind = 'SUBSCRIPTION'
                              AND (i.office_id = o.id OR i.subscription_id = s.id))
                       OR EXISTS (
                           SELECT FROM billing_flat_rate_contract c
                            WHERE c.office_id = o.id AND c.kind = 'LAUNCH_PAID_PROMOTION'
                              AND billing_launch_paid_promotion_refund_closed(c.id))
                       AS purchase_record,
                   EXISTS (
                       SELECT FROM billing_launch_promotion_enrollment e
                        WHERE e.office_id = o.id AND e.policy_version = :policy
                          AND e.status = 'INELIGIBLE' AND e.offer = 'NONE')
                       AS recorded,
                   EXISTS (
                       SELECT FROM billing_launch_promotion_enrollment e
                        WHERE e.office_id <> o.id
                          AND (e.registration_authority, e.real_estate_license_number)
                              = (o.registration_authority, o.real_estate_license_number))
                       AS identity_recorded_elsewhere,
                   EXISTS (
                       SELECT FROM office_registration r
                        WHERE r.resulting_office_id = o.id AND r.status = 'APPROVED'
                          AND r.reviewed_at IS NOT NULL AND r.reviewed_at <= :now
                          AND (r.registration_authority, r.real_estate_license_number)
                              = (o.registration_authority, o.real_estate_license_number))
                       AS verified,
                   EXISTS (
                       SELECT FROM billing_launch_promotion_target t
                        WHERE (t.registration_authority, t.real_estate_license_number)
                              = (o.registration_authority, o.real_estate_license_number))
                       AS special_target
              FROM office o
              JOIN subscription s ON s.office_id = o.id
             WHERE o.id = :office
            """)
        .param("office", officeId)
        .param("policy", LaunchPromotionEnrollmentService.POLICY_VERSION)
        .param("now", Timestamp.from(now))
        .query(
            (rs, row) ->
                new Facts(
                    SubscriptionStatus.valueOf(rs.getString("status")),
                    rs.getBoolean("startable"),
                    rs.getBoolean("promotion_contract"),
                    rs.getBoolean("other_benefit"),
                    rs.getBoolean("purchase_record"),
                    rs.getBoolean("recorded"),
                    rs.getBoolean("identity_recorded_elsewhere"),
                    rs.getBoolean("verified"),
                    rs.getBoolean("special_target")))
        .optional();
  }

  static BusinessException notOpen(BillingContextService context, Long officeId) {
    return refused(
        ErrorCode.FEATURE_NOT_OPEN,
        context.isInternalTestOffice(officeId)
            ? Reason.INTERNAL_TEST_OFFICE
            : Reason.OFFICE_NOT_OPENED);
  }

  static BusinessException refused(ErrorCode code, Reason reason) {
    return BusinessException.withDetails(
        code, Map.of("reason", reason.name(), "nextAction", reason.nextAction.name()));
  }

  private record Facts(
      SubscriptionStatus status,
      boolean startable,
      boolean promotionContract,
      boolean otherBenefit,
      boolean purchaseRecord,
      boolean recorded,
      boolean identityRecordedElsewhere,
      boolean verified,
      boolean specialTarget) {}

  public enum NextAction {
    CREATE_QUOTE,
    CONFIRM_CONTRACT,
    REGISTER_CARD,
    GIVE_CONSENT,
    PAY,
    WAIT_PAYMENT_RESULT,
    APPLY_PROMOTION,
    CONTINUE_PROMOTION,
    WAIT_FOR_OPENING,
    WAIT_FOR_PUBLICATION,
    CONTACT_SUPPORT,
    NONE
  }

  public enum Reason {
    QUOTE_REQUIRED(NextAction.CREATE_QUOTE),
    CONTRACT_REQUIRED(NextAction.CONFIRM_CONTRACT),
    CARD_REQUIRED(NextAction.REGISTER_CARD),
    CONSENT_REQUIRED(NextAction.GIVE_CONSENT),
    PAYMENT_VERIFYING(NextAction.WAIT_PAYMENT_RESULT),
    PROMOTION_AVAILABLE(NextAction.APPLY_PROMOTION),
    PROMOTION_CONTRACT_ACTIVE(NextAction.CONTINUE_PROMOTION),
    OFFICE_NOT_OPENED(NextAction.WAIT_FOR_OPENING),
    INTERNAL_TEST_OFFICE(NextAction.CONTACT_SUPPORT),
    BASIS_NOT_PUBLISHED(NextAction.WAIT_FOR_PUBLICATION),
    NO_PLAN_FOR_SEATS(NextAction.CONTACT_SUPPORT),
    REGISTRATION_NOT_VERIFIED(NextAction.CONTACT_SUPPORT),
    ELIGIBILITY_UNDER_REVIEW(NextAction.CONTACT_SUPPORT),
    PREVIOUS_PURCHASE_RECORD(NextAction.CONTACT_SUPPORT),
    SUBSCRIPTION_NOT_ELIGIBLE(NextAction.CONTACT_SUPPORT),
    OTHER_BENEFIT(NextAction.NONE),
    ALREADY_PAID(NextAction.NONE);

    private final NextAction nextAction;

    Reason(NextAction nextAction) {
      this.nextAction = nextAction;
    }
  }

  @Schema(description = "이 사무소가 정상 요금으로 첫 결제를 할 수 있는지와 남은 절차")
  public record GeneralFirstPaid(
      @Schema(description = "정상 요금 첫 결제 절차를 지금 진행할 수 있는지") boolean available,
      @Schema(description = "계약, 카드, 동의를 모두 마쳐 첫 결제만 남았는지") boolean firstPaymentReady,
      @Schema(
              description =
                  "아직 결제할 수 없는 이유. 첫 결제만 남았으면 null. INTERNAL_TEST_OFFICE는 내부 시험 사무소라 정상 요금"
                      + " 계약 대상이 아니라는 뜻이고, NO_PLAN_FOR_SEATS는 현재 인원을 받는 게시 요금제가 없다는 뜻이다",
              nullable = true)
          Reason reason,
      @Schema(description = "다음에 할 일") NextAction nextAction) {

    static GeneralFirstPaid blocked(Reason reason) {
      return new GeneralFirstPaid(false, false, reason, reason.nextAction);
    }

    static GeneralFirstPaid step(Reason reason) {
      return new GeneralFirstPaid(true, false, reason, reason.nextAction);
    }

    static GeneralFirstPaid ready() {
      return new GeneralFirstPaid(true, true, null, NextAction.PAY);
    }
  }
}
