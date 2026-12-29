package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.PromotionRepository;
import com.sairo.be.domain.billing.repository.PromotionRepository.Campaign;
import com.sairo.be.domain.billing.repository.SubscriptionCancellationRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.LaunchPromotionPolicy.Offer;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.office.service.OfficeClosureMembershipService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Fulfills a verified launch benefit after the current office owner expressly starts it. */
@Profile("!migrate")
@Service
public class LaunchTrialEntitlementService {
  private static final String CAMPAIGN_PREFIX = "LAUNCH_DEC_2026_";

  private final JdbcClient jdbc;
  private final Clock clock;
  private final AdvisoryLock locks;
  private final OfficeClosureMembershipService memberships;
  private final PromotionRepository promotions;
  private final SubscriptionRepository subscriptions;
  private final SubscriptionCancellationRepository cancellations;
  private final BillingQueryRepository billingQueries;
  private final TermsCatalogService terms;
  private final BillingNoticeDispatcher noticeDispatcher;
  private final boolean enabled;

  public LaunchTrialEntitlementService(
      JdbcClient jdbc,
      Clock clock,
      AdvisoryLock locks,
      OfficeClosureMembershipService memberships,
      PromotionRepository promotions,
      SubscriptionRepository subscriptions,
      SubscriptionCancellationRepository cancellations,
      BillingQueryRepository billingQueries,
      TermsCatalogService terms,
      BillingNoticeDispatcher noticeDispatcher,
      @Value("${sairo.billing.launch-trial-entitlement-enabled:false}") boolean enabled) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.locks = locks;
    this.memberships = memberships;
    this.promotions = promotions;
    this.subscriptions = subscriptions;
    this.cancellations = cancellations;
    this.billingQueries = billingQueries;
    this.terms = terms;
    this.noticeDispatcher = noticeDispatcher;
    this.enabled = enabled;
  }

  @Transactional(readOnly = true)
  public ApplicationStatus status(StaffPrincipal owner, UUID quoteId) {
    if (!hasActiveOwner(owner)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    long officeId = owner.officeId();
    var issued = fulfillment(officeId);
    if (issued.isPresent()) {
      Fulfillment existing = issued.get();
      Entitlement entitlement = existing.entitlement();
      return new ApplicationStatus(
          enabled,
          false,
          new IssuedTrial(
              existing.grantStatus(),
              entitlement.planCode(),
              entitlement.memberLimit(),
              entitlement.monthlyAmountWon(),
              entitlement.startsAt(),
              entitlement.endsAt()));
    }
    if (!enabled || quoteId == null) {
      return new ApplicationStatus(enabled, false, null);
    }
    try {
      Instant now = now();
      requireOwnedQuote(owner, quoteId);
      requireCampaign(requireEligibility(officeId, now, false), false);
      long subscriptionId =
          subscriptions
              .findIdByOfficeId(officeId)
              .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
      requireUnchargedSubscription(subscriptionId);
      requireSeatCapacity(officeId, requireAcceptedQuote(owner, quoteId, now).memberLimit());
      boolean existingTerm =
          jdbc.sql("SELECT EXISTS (SELECT FROM billing_office_seat_term WHERE office_id = :office)")
              .param("office", officeId)
              .query(Boolean.class)
              .single();
      return new ApplicationStatus(true, !existingTerm, null);
    } catch (BusinessException e) {
      return new ApplicationStatus(true, false, null);
    }
  }

  @Transactional
  public Entitlement activate(StaffPrincipal owner, UUID quoteId) {
    if (!enabled) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    requireOwner(owner);
    requireOwnedQuote(owner, quoteId);
    long officeId = owner.officeId();
    Optional<Fulfillment> existing = fulfillment(officeId);
    if (existing.isPresent()) {
      Fulfillment record = existing.get();
      if (record.membershipId() != owner.membershipId()) {
        throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
      }
      if (!record.entitlement().quoteId().equals(quoteId)) {
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      }
      return record.entitlement();
    }

    Eligibility eligibility = requireEligibility(officeId, now(), true);
    Campaign campaign = requireCampaign(eligibility, true);
    locks.lockForTransaction("billing:office-subscription:" + officeId);
    long subscriptionId =
        subscriptions
            .findIdByOfficeId(officeId)
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    locks.lockForTransaction("billing:subscription:" + subscriptionId);
    Subscription subscription = requireUnchargedSubscription(subscriptionId);

    jdbc.sql("SELECT billing_lock_office_seats(:office)")
        .param("office", officeId)
        .query(Long.class)
        .single();
    Instant now = now();
    if (!now.isBefore(eligibility.endsAt())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    AcceptedQuote quote = requireAcceptedQuote(owner, quoteId, now);
    int occupied = requireSeatCapacity(officeId, quote.memberLimit());
    long seatRevision = bindSeatTerm(officeId, quoteId, quote);

    Instant end = later(eligibility.endsAt(), subscription.getTrialEndsAt());
    if (subscription.getStatus() == SubscriptionStatus.TRIAL) {
      end = later(end, subscription.getFirstBillingScheduledAt());
    }
    Instant firstPeriodEnd = earlier(BillingPeriods.boundary(now, 1), end);
    applyPromotionTrial(subscription, campaign.id(), now, end);
    long grantId =
        promotions.createGrant(
            campaign.id(),
            officeId,
            subscriptionId,
            now,
            end,
            firstPeriodEnd,
            null,
            owner.membershipId());
    writeFulfillment(officeId, quoteId, seatRevision, grantId, subscriptionId, now, end);
    promotions.createPeriod(
        promotions.lockGrant(grantId).orElseThrow(),
        now,
        firstPeriodEnd,
        quote.monthlyAmountWon(),
        priceVersion(quote.planCode(), quote.priceRevision()),
        occupied,
        quote.planCode().name());
    noticeDispatcher.freePeriodStarted(
        officeId, quote.planCode().name(), quote.memberLimit(), quote.monthlyAmountWon(), now, end);
    return new Entitlement(
        quoteId, quote.planCode(), quote.memberLimit(), quote.monthlyAmountWon(), 0, now, end);
  }

  private void requireOwner(StaffPrincipal owner) {
    if (owner == null
        || owner.officeId() == null
        || owner.membershipId() == null
        || !memberships.lockAndCheckOwner(owner.officeId(), owner.membershipId())
        || !hasActiveOwner(owner)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private boolean hasActiveOwner(StaffPrincipal owner) {
    return owner != null
        && owner.officeId() != null
        && owner.membershipId() != null
        && owner.userId() != null
        && jdbc.sql(
                """
                SELECT EXISTS (
                    SELECT FROM office_membership m JOIN app_user u ON u.id = m.user_id
                        JOIN office o ON o.id = m.office_id
                     WHERE m.id = :membership AND m.user_id = :user AND m.office_id = :office
                       AND m.status = 'APPROVED' AND m.role = 'OWNER'
                       AND u.account_status = 'ACTIVE' AND o.closed_at IS NULL)
                """)
            .param("membership", owner.membershipId())
            .param("user", owner.userId())
            .param("office", owner.officeId())
            .query(Boolean.class)
            .single();
  }

  private Optional<Fulfillment> fulfillment(long officeId) {
    return jdbc.sql(
            """
            SELECT e.quote_id, q.quoted_by_membership_id, p.plan_code, p.member_limit,
                   p.displayed_monthly_amount_won, e.starts_at, g.free_ends_at AS ends_at,
                   g.status AS grant_status
              FROM billing_launch_trial_entitlement e
              JOIN billing_flat_rate_quote q ON q.id = e.quote_id AND q.office_id = e.office_id
              JOIN billing_flat_rate_price_version p ON (p.plan_code, p.revision) = (q.plan_code, q.price_revision)
              JOIN promotion_grant g ON g.id = e.grant_id AND g.office_id = e.office_id
             WHERE e.office_id = :office
            """)
        .param("office", officeId)
        .query(
            (rs, row) ->
                new Fulfillment(
                    rs.getLong("quoted_by_membership_id"),
                    rs.getString("grant_status"),
                    new Entitlement(
                        rs.getObject("quote_id", UUID.class),
                        PlanCode.valueOf(rs.getString("plan_code")),
                        rs.getInt("member_limit"),
                        rs.getLong("displayed_monthly_amount_won"),
                        0,
                        instant(rs, "starts_at"),
                        instant(rs, "ends_at"))))
        .optional();
  }

  private void requireOwnedQuote(StaffPrincipal owner, UUID quoteId) {
    if (quoteId == null
        || !jdbc.sql(
                """
                SELECT EXISTS (
                    SELECT FROM billing_flat_rate_quote
                     WHERE id = :quote AND office_id = :office AND quoted_by_membership_id = :membership)
                """)
            .param("quote", quoteId)
            .param("office", owner.officeId())
            .param("membership", owner.membershipId())
            .query(Boolean.class)
            .single()) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  private Eligibility requireEligibility(long officeId, Instant now, boolean lock) {
    return jdbc.sql(
            """
            SELECT e.offer, e.free_months, e.ends_at
              FROM billing_launch_promotion_enrollment e
              JOIN office_registration r ON r.resulting_office_id = e.office_id
              JOIN office o ON o.id = e.office_id
             WHERE e.office_id = :office AND e.policy_version = :policy AND e.status = 'ACTIVATED'
               AND e.starts_at <= :now AND :now < e.ends_at AND r.status = 'APPROVED'
               AND (r.registration_authority, office_license_key(r.real_estate_license_number), r.reviewed_at)
                   = (e.registration_authority, office_license_key(e.real_estate_license_number), e.joined_at)
               AND (o.registration_authority, office_license_key(o.real_estate_license_number))
                   = (e.registration_authority, office_license_key(e.real_estate_license_number))
            """
                + (lock ? " FOR UPDATE OF e" : ""))
        .param("office", officeId)
        .param("policy", LaunchPromotionEnrollmentService.POLICY_VERSION)
        .param("now", Timestamp.from(now))
        .query(
            (rs, row) ->
                new Eligibility(
                    Offer.valueOf(rs.getString("offer")),
                    rs.getInt("free_months"),
                    instant(rs, "ends_at")))
        .optional()
        .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
  }

  private Campaign requireCampaign(Eligibility eligibility, boolean lock) {
    String code = CAMPAIGN_PREFIX + eligibility.offer().name();
    Campaign campaign =
        jdbc.sql("SELECT id FROM promotion_campaign WHERE code = :code")
            .param("code", code)
            .query(Long.class)
            .optional()
            .flatMap(lock ? promotions::lockCampaign : promotions::campaign)
            .orElseThrow(() -> new BusinessException(ErrorCode.FEATURE_NOT_OPEN));
    if (!code.equals(campaign.code())
        || !"ACTIVE".equals(campaign.status())
        || campaign.selfRedeemable()
        || eligibility.freeMonths() < 1
        || (campaign.maxOffices() != null
            && promotions.grantsCount(campaign.id()) >= campaign.maxOffices())) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    return campaign;
  }

  private Subscription requireUnchargedSubscription(long subscriptionId) {
    Subscription subscription =
        subscriptions
            .findById(subscriptionId)
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    if ((subscription.getStatus() != SubscriptionStatus.PRE_PAYMENT
            && subscription.getStatus() != SubscriptionStatus.TRIAL)
        || subscription.getCurrentPeriodStart() != null
        || subscription.getCurrentPeriodEnd() != null
        || subscription.getCycleAnchorAt() != null
        || subscription.getEndedAt() != null
        || subscription.getPromotionCampaignId() != null
        || billingQueries.countInvoices(subscriptionId) != 0
        || promotions.hasAnyGrantForSubscription(subscriptionId)
        || cancellations
            .findFirstBySubscriptionIdAndRevokedAtIsNullOrderByIdDesc(subscriptionId)
            .isPresent()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return subscription;
  }

  private AcceptedQuote requireAcceptedQuote(StaffPrincipal owner, UUID quoteId, Instant now) {
    String termsVersion =
        terms
            .findInForceByCode(PurchaseConsentService.PURCHASE_TERMS_CODE)
            .orElseThrow(() -> new BusinessException(ErrorCode.FEATURE_NOT_OPEN))
            .version();
    return jdbc.sql(
            """
            SELECT p.plan_code, p.revision, p.member_limit, p.displayed_monthly_amount_won,
                   p.terms_code, p.terms_version, p.terms_content_hash,
                   q.accepted_at IS NOT NULL AND q.accepted_at <= :now
                       AND p.vat_included AND q.total_amount_won = p.displayed_monthly_amount_won
                       AND p.terms_version = :termsVersion AND t.content_hash = p.terms_content_hash
                       AND NOT EXISTS (
                           SELECT FROM billing_flat_rate_price_version newer
                            WHERE newer.plan_code = p.plan_code AND newer.effective_at <= :now
                              AND (newer.effective_at, newer.revision) > (p.effective_at, p.revision))
                       AS valid
              FROM billing_flat_rate_quote q
              JOIN billing_flat_rate_price_version p ON (p.plan_code, p.revision) = (q.plan_code, q.price_revision)
              JOIN terms_catalog t ON (t.terms_code, t.terms_version) = (p.terms_code, p.terms_version)
             WHERE q.id = :quote AND q.office_id = :office AND q.quoted_by_membership_id = :membership
               AND p.effective_at <= :now
            """)
        .param("quote", quoteId)
        .param("office", owner.officeId())
        .param("membership", owner.membershipId())
        .param("now", Timestamp.from(now))
        .param("termsVersion", termsVersion)
        .query(
            (rs, row) -> {
              if (!rs.getBoolean("valid")) {
                throw new BusinessException(ErrorCode.INVALID_TRANSITION);
              }
              return new AcceptedQuote(
                  PlanCode.valueOf(rs.getString("plan_code")),
                  rs.getInt("revision"),
                  rs.getInt("member_limit"),
                  rs.getLong("displayed_monthly_amount_won"),
                  rs.getString("terms_code"),
                  rs.getString("terms_version"),
                  rs.getString("terms_content_hash"));
            })
        .optional()
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private int requireSeatCapacity(long officeId, int limit) {
    long occupied =
        jdbc.sql("SELECT billing_count_office_seats(:office)")
            .param("office", officeId)
            .query(Long.class)
            .single();
    if (occupied < 1) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (occupied > limit) {
      throw new BusinessException(ErrorCode.OFFICE_SEAT_LIMIT_EXCEEDED);
    }
    return (int) occupied;
  }

  private long bindSeatTerm(long officeId, UUID quoteId, AcceptedQuote quote) {
    return jdbc.sql(
            """
            INSERT INTO billing_office_seat_term (office_id, plan_code, member_limit,
                monthly_amount_won, terms_code, terms_version, terms_content_hash, agreement_reference)
            SELECT :office, :plan, :limit, :amount, :termsCode, :termsVersion, :termsHash, :reference
             WHERE NOT EXISTS (SELECT FROM billing_office_seat_term WHERE office_id = :office)
            RETURNING revision
            """)
        .param("office", officeId)
        .param("plan", quote.planCode().name())
        .param("limit", quote.memberLimit())
        .param("amount", quote.monthlyAmountWon())
        .param("termsCode", quote.termsCode())
        .param("termsVersion", quote.termsVersion())
        .param("termsHash", quote.termsHash())
        .param("reference", "LAUNCH_TRIAL_QUOTE:" + quoteId)
        .query(Long.class)
        .optional()
        .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
  }

  private void applyPromotionTrial(
      Subscription subscription, long campaign, Instant now, Instant end) {
    Instant oldStart = subscription.getTrialStartedAt();
    Long oldEvent = subscription.getTrialEventId();
    subscription.applyPromotionTrial(
        oldStart == null ? now : earlier(oldStart, now), end, campaign);
    if (oldEvent != null) {
      subscription.extendTrial(end, oldEvent);
    }
    subscriptions.saveAndFlush(subscription);
  }

  private void writeFulfillment(
      long officeId,
      UUID quoteId,
      long seatRevision,
      long grantId,
      long subscriptionId,
      Instant start,
      Instant end) {
    jdbc.sql(
            """
            INSERT INTO billing_launch_trial_entitlement (office_id, quote_id, seat_revision,
                grant_id, subscription_id, starts_at, ends_at, activated_at)
            VALUES (:office, :quote, :revision, :grant, :subscription, :start, :end, :start)
            """)
        .param("office", officeId)
        .param("quote", quoteId)
        .param("revision", seatRevision)
        .param("grant", grantId)
        .param("subscription", subscriptionId)
        .param("start", Timestamp.from(start))
        .param("end", Timestamp.from(end))
        .update();
  }

  static boolean isLaunchCampaign(String code) {
    return (CAMPAIGN_PREFIX + Offer.GENERAL.name()).equals(code)
        || (CAMPAIGN_PREFIX + Offer.OUTREACH.name()).equals(code)
        || (CAMPAIGN_PREFIX + Offer.INTERVIEW.name()).equals(code);
  }

  static String priceVersion(PlanCode plan, int revision) {
    return "FLAT_RATE_" + plan.name() + "_V" + revision;
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    return rs.getTimestamp(column).toInstant();
  }

  private static Instant earlier(Instant first, Instant second) {
    return first.isBefore(second) ? first : second;
  }

  private static Instant later(Instant first, Instant second) {
    return second != null && second.isAfter(first) ? second : first;
  }

  private record Eligibility(Offer offer, int freeMonths, Instant endsAt) {}

  private record AcceptedQuote(
      PlanCode planCode,
      int priceRevision,
      int memberLimit,
      long monthlyAmountWon,
      String termsCode,
      String termsVersion,
      String termsHash) {}

  private record Fulfillment(long membershipId, String grantStatus, Entitlement entitlement) {}

  public record ApplicationStatus(boolean enabled, boolean canApply, IssuedTrial issuedTrial) {}

  public record IssuedTrial(
      String status,
      PlanCode planCode,
      int memberLimit,
      long monthlyAmountWon,
      Instant startsAt,
      Instant endsAt) {}

  public record Entitlement(
      UUID quoteId,
      PlanCode planCode,
      int memberLimit,
      long monthlyAmountWon,
      long chargedAmountWon,
      Instant startsAt,
      Instant endsAt) {}
}
