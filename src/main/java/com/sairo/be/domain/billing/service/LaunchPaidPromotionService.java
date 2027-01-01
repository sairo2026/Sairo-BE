package com.sairo.be.domain.billing.service;

import static com.sairo.be.global.support.TimeRules.toDisplay;
import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.sairo.be.domain.auth.entity.ConsentPath;
import com.sairo.be.domain.auth.entity.TermsAgreement;
import com.sairo.be.domain.auth.repository.TermsAgreementRepository;
import com.sairo.be.domain.billing.entity.BillingCustomer;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionPlan;
import com.sairo.be.domain.billing.entity.SubscriptionPurchaseConsent;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.repository.LateFirstPayments;
import com.sairo.be.domain.billing.repository.SubscriptionPurchaseConsentRepository;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService.Revision;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService.Snapshot;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.legal.service.TermsVersionView;
import com.sairo.be.domain.office.service.OfficeClosureMembershipService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.port.PgAccess;
import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.IdempotentRequests;
import io.swagger.v3.oas.annotations.media.Schema;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * 출시 유료 프로모션 신청·동의 흐름이다. 금액과 일정은 모두 서버가 정한다. 첫 할인 결제는 대표가 기존 첫 결제 요청 API로 직접 승인하고, 결제 성공과 혜택 기록은 결제
 * 반영 트랜잭션에서 함께 일어난다({@link LaunchPaidPromotionBenefits}).
 */
@Profile("!migrate")
@Service
public class LaunchPaidPromotionService {

  public static final String KIND = "LAUNCH_PAID_PROMOTION";

  /**
   * 해지와 환불 기준 안내 문장이다. 구독·결제 약관의 해지·환불 조항을 그대로 요약한 것이며 새 조건을 만들지 않는다. 계약 확정·동의·재동의 문구에 모두 넣는다. 문구
   * 버전 문자열은 데이터베이스 제약 때문에 그대로이고, 변경 전 문구와 변경 후 문구는 저장된 본문과 해시로 구분한다.
   */
  static final String CANCELLATION_REFUND_NOTICE =
      "해지는 구독 화면에서 언제든 예약할 수 있으며, 해지를 예약하면 현재 이용 기간이 끝날 때 구독이 종료되고 다음 결제부터 청구되지 않습니다."
          + " 이미 결제한 이용 기간은 해지만으로는 환불하지 않으며, 무료 기간은 청구서가 없으므로 금액으로 환불하지 않습니다. 사무소를 바로 종료하거나 사무소 인증이"
          + " 중단된 경우, 중복 결제나 잘못 결제된 금액, 사이로의 서비스 장애가 있는 경우의 환불은 구독 구매 약관의 환불 조항에 따릅니다."
          + " 관련 법령에 따른 청약철회 등 이용자의 권리는 제한되지 않습니다.";

  public static final String CONTRACT_STATEMENT_VERSION = "LAUNCH_PAID_PROMOTION_CONTRACT_V1";
  public static final String CONSENT_STATEMENT_VERSION = "LAUNCH_PAID_PROMOTION_CONSENT_V1";
  public static final String CONTRACT_STATEMENT_VERSION_V2 = "LAUNCH_PAID_PROMOTION_CONTRACT_V2";
  public static final String CONSENT_STATEMENT_VERSION_V2 = "LAUNCH_PAID_PROMOTION_CONSENT_V2";
  public static final String RENEWAL_CONSENT_STATEMENT_VERSION_V2 = "LAUNCH_RENEWAL_CONSENT_V2";
  public static final String REFUND_TERMS_ACK_CODE = "REFUND_TERMS_ACK_V1";
  public static final String RECONSENT_STATEMENT_VERSION =
      FlatRatePaidConversionService.RECONSENT_STATEMENT_VERSION;
  private static final String CONTRACT_OPERATION =
      "POST /api/subscriptions/launch-paid-promotion/contract";
  private static final String CONSENT_OPERATION =
      "POST /api/subscriptions/launch-paid-promotion/consent";
  private static final String WITHDRAW_OPERATION =
      "POST /api/subscriptions/launch-paid-promotion/withdraw";
  static final long RENEWAL_CONSENT_DAYS = 30;

  private final JdbcClient jdbc;
  private final Clock clock;
  private final AdvisoryLock locks;
  private final OfficeClosureMembershipService memberships;
  private final TermsCatalogService terms;
  private final TermsAgreementRepository termsAgreements;
  private final SubscriptionPurchaseConsentRepository consents;
  private final BillingCustomerRepository customers;
  private final BillingContextService context;
  private final PaymentGatewayRouter router;
  private final IdempotentRequests idempotency;
  private final ObjectMapper mapper;
  private final LaunchPaidPromotionPolicyService policies;
  private final ConsentWithdrawals consentWithdrawals;
  private final boolean enabled;
  private final boolean requireLiveCard;
  private final Set<Long> testOfficeIds;
  private final LiveBillingOpenings openings;
  private final boolean statementV2;
  private BillingNoticeDispatcher noticeDispatcher;

  public LaunchPaidPromotionService(
      JdbcClient jdbc,
      Clock clock,
      AdvisoryLock locks,
      OfficeClosureMembershipService memberships,
      TermsCatalogService terms,
      TermsAgreementRepository termsAgreements,
      SubscriptionPurchaseConsentRepository consents,
      BillingCustomerRepository customers,
      BillingContextService context,
      PaymentGatewayRouter router,
      IdempotentRequests idempotency,
      ObjectMapper mapper,
      LaunchPaidPromotionPolicyService policies,
      ConsentWithdrawals consentWithdrawals,
      boolean enabled,
      boolean requireLiveCard) {
    this(
        jdbc,
        clock,
        locks,
        memberships,
        terms,
        termsAgreements,
        consents,
        customers,
        context,
        router,
        idempotency,
        mapper,
        policies,
        consentWithdrawals,
        enabled,
        requireLiveCard,
        List.of());
  }

  public LaunchPaidPromotionService(
      JdbcClient jdbc,
      Clock clock,
      AdvisoryLock locks,
      OfficeClosureMembershipService memberships,
      TermsCatalogService terms,
      TermsAgreementRepository termsAgreements,
      SubscriptionPurchaseConsentRepository consents,
      BillingCustomerRepository customers,
      BillingContextService context,
      PaymentGatewayRouter router,
      IdempotentRequests idempotency,
      ObjectMapper mapper,
      LaunchPaidPromotionPolicyService policies,
      ConsentWithdrawals consentWithdrawals,
      boolean enabled,
      boolean requireLiveCard,
      List<Long> testOfficeIds) {
    this(
        jdbc,
        clock,
        locks,
        memberships,
        terms,
        termsAgreements,
        consents,
        customers,
        context,
        router,
        idempotency,
        mapper,
        policies,
        consentWithdrawals,
        enabled,
        requireLiveCard,
        testOfficeIds,
        "V1",
        false);
  }

  public LaunchPaidPromotionService(
      JdbcClient jdbc,
      Clock clock,
      AdvisoryLock locks,
      OfficeClosureMembershipService memberships,
      TermsCatalogService terms,
      TermsAgreementRepository termsAgreements,
      SubscriptionPurchaseConsentRepository consents,
      BillingCustomerRepository customers,
      BillingContextService context,
      PaymentGatewayRouter router,
      IdempotentRequests idempotency,
      ObjectMapper mapper,
      LaunchPaidPromotionPolicyService policies,
      ConsentWithdrawals consentWithdrawals,
      boolean enabled,
      boolean requireLiveCard,
      List<Long> testOfficeIds,
      String statementVersion,
      boolean refundEndEnabled) {
    this(
        jdbc,
        clock,
        locks,
        memberships,
        terms,
        termsAgreements,
        consents,
        customers,
        context,
        router,
        idempotency,
        mapper,
        policies,
        consentWithdrawals,
        enabled,
        requireLiveCard,
        testOfficeIds,
        statementVersion,
        refundEndEnabled,
        null);
  }

  @Autowired
  public LaunchPaidPromotionService(
      JdbcClient jdbc,
      Clock clock,
      AdvisoryLock locks,
      OfficeClosureMembershipService memberships,
      TermsCatalogService terms,
      TermsAgreementRepository termsAgreements,
      SubscriptionPurchaseConsentRepository consents,
      BillingCustomerRepository customers,
      BillingContextService context,
      PaymentGatewayRouter router,
      IdempotentRequests idempotency,
      ObjectMapper mapper,
      LaunchPaidPromotionPolicyService policies,
      ConsentWithdrawals consentWithdrawals,
      @Value("${sairo.billing.launch-paid-promotion-enabled:false}") boolean enabled,
      @Value("#{environment.acceptsProfiles(T(org.springframework.core.env.Profiles).of('prod'))}")
          boolean requireLiveCard,
      @Value("${sairo.billing.launch-paid-promotion-test-office-ids:}") List<Long> testOfficeIds,
      @Value("${sairo.billing.launch-paid-promotion-statement-version:V1}") String statementVersion,
      @Value("${sairo.billing.refund-subscription-end-enabled:false}") boolean refundEndEnabled,
      LiveBillingOpenings openings) {
    this.openings = openings;
    this.statementV2 = parseStatementVersion(statementVersion);
    if (statementV2 && !refundEndEnabled) {
      throw new IllegalStateException("V2 문구를 적용하려면 첫 결제 전액 환불 후 구독 종료 기능을 켜야 합니다.");
    }
    this.testOfficeIds = testOfficeIds == null ? Set.of() : Set.copyOf(testOfficeIds);
    this.jdbc = jdbc;
    this.clock = clock;
    this.locks = locks;
    this.memberships = memberships;
    this.terms = terms;
    this.termsAgreements = termsAgreements;
    this.consents = consents;
    this.customers = customers;
    this.context = context;
    this.router = router;
    this.idempotency = idempotency;
    this.mapper = mapper;
    this.policies = policies;
    this.consentWithdrawals = consentWithdrawals;
    this.enabled = enabled;
    this.requireLiveCard = requireLiveCard;
  }

  public boolean enabled() {
    return enabled;
  }

  private static boolean parseStatementVersion(String value) {
    String normalized = value == null ? "" : value.trim();
    if (normalized.isEmpty() || normalized.equals("V1")) {
      return false;
    }
    if (normalized.equals("V2")) {
      return true;
    }
    throw new IllegalArgumentException(
        "sairo.billing.launch-paid-promotion-statement-version must be V1 or V2");
  }

  /** 전체 스위치가 꺼져 있어도 시험 사무소 목록에 있는 사무소는 대표 시험을 위해 연다. 공개 응답과 다른 사무소에는 영향이 없다. 서버가 사무소 id로만 판정한다. */
  private boolean openFor(long officeId) {
    if (openings != null && openings.isNewInternalTestOffice(officeId)) {
      return openings.internalTestManualPaymentOpen(officeId);
    }
    return enabled
        || testOfficeIds.contains(officeId)
        || (openings != null && openings.isOpen(officeId));
  }

  @Transactional(readOnly = true)
  public PromotionStatus status(StaffPrincipal owner, PlanCode planCode) {
    requireActiveOwner(owner);
    Instant now = now();
    long officeId = owner.officeId();
    Optional<StoredContract> stored = storedContract(officeId);
    if (stored.isPresent()) {
      return contractStatus(officeId, stored.get(), now);
    }
    if (!openFor(officeId)) {
      return PromotionStatus.unavailable(false, Reason.FEATURE_OFF, null);
    }
    Snapshot snapshot = policies.snapshot(now);
    Policy policy = Policy.of(snapshot);
    if (snapshot.revision() == null) {
      return PromotionStatus.unavailable(true, Reason.NOT_SCHEDULED, null);
    }
    Reason closed = closedReason(snapshot);
    if (closed != null) {
      return PromotionStatus.unavailable(true, closed, policy);
    }
    Revision revision = snapshot.revision();
    Reason ineligible = ineligibility(officeId, revision, now);
    if (ineligible != null) {
      return PromotionStatus.unavailable(true, ineligible, policy);
    }
    Offer offer = null;
    String offerUnavailable = null;
    if (planCode != null) {
      if (!revision.allowsPlan(planCode.name())) {
        offerUnavailable = Reason.PLAN_NOT_ELIGIBLE.name();
      } else {
        try {
          offer = draft(owner, planCode, revision, now);
        } catch (BusinessException e) {
          offerUnavailable = e.getErrorCode().name();
        }
      }
    }
    return new PromotionStatus(
        true,
        State.ELIGIBLE,
        null,
        policy,
        offer,
        offerUnavailable,
        null,
        null,
        offer == null
            ? null
            : ScheduleView.preview(
                LaunchPaidPromotionSchedule.schedule(now, revision.freeMonths())),
        cardReady(officeId),
        false,
        true);
  }

  @Transactional
  public PromotionStatus contract(
      StaffPrincipal owner, ContractRequest request, String idempotencyKey) {
    if (!enabled && (owner == null || owner.officeId() == null || !openFor(owner.officeId()))) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    requireOwner(owner);
    if (request == null
        || request.planCode() == null
        || request.planCode() == PlanCode.BUSINESS_MAX
        || !request.confirmed()
        || (statementV2 && !acknowledged(request.refundTermsAcknowledged()))) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    return idempotency.execute(
        owner,
        CONTRACT_OPERATION,
        idempotencyKey,
        mapper.valueToTree(request),
        PromotionStatus.class,
        200,
        () -> contractOnce(owner, request));
  }

  private static boolean acknowledged(Boolean value) {
    return Boolean.TRUE.equals(value);
  }

  private static String refundAckCode(boolean v2Checks, Boolean refundTermsAcknowledged) {
    if (v2Checks) {
      return LaunchPromotionStatementV2.CHECK_REFUND_TERMS_V2_CODE;
    }
    return acknowledged(refundTermsAcknowledged) ? REFUND_TERMS_ACK_CODE : null;
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  private static boolean firstPurchaseFreeMonthsSupported(StoredContract contract) {
    return LaunchPromotionStatementV2.supportsFirstPurchase(contract.freeMonths());
  }

  private static Instant previewFirstNormalChargeAt(Instant now, int freeMonths) {
    return LaunchPaidPromotionSchedule.schedule(now, freeMonths).freePeriodEndsAt();
  }

  private PromotionStatus contractOnce(StaffPrincipal owner, ContractRequest request) {
    long officeId = owner.officeId();
    locks.lockForTransaction("billing:office-subscription:" + officeId);
    Subscription subscription = context.requireSubscription(officeId);
    locks.lockForTransaction("billing:subscription:" + subscription.getId());
    jdbc.sql("SELECT billing_lock_office_seats(:office)")
        .param("office", officeId)
        .query(Long.class)
        .single();
    jdbc.sql("SELECT id FROM office_registration WHERE resulting_office_id = :office FOR KEY SHARE")
        .param("office", officeId)
        .query(Long.class)
        .list();
    context.lockOpeningForTransaction(officeId);
    if (!enabled && !openFor(officeId)) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    Optional<StoredContract> existing = storedContract(officeId);
    if (existing.isPresent()) {
      StoredContract stored = existing.get();
      if (stored.membershipId() != owner.membershipId()
          || !stored.planCode().equals(request.planCode().name())
          || stored.policyRevisionId() != request.policyRevisionId()) {
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      }
      return status(owner, null);
    }
    context.requireOfficeNotRevoked(officeId);
    VerifiedEmailRequirement.require(jdbc, owner.userId());
    // Match the policy approval and contract trigger lock. A queued confirmation
    // must use the time and terms in force after the preceding writer finishes.
    locks.lockForTransaction("billing:launch-paid-promotion:" + policies.program());
    Instant now = now();
    Snapshot snapshot = policies.snapshot(now);
    Revision revision = snapshot.revision();
    if (revision == null
        || closedReason(snapshot) != null
        || revision.id() != request.policyRevisionId()
        || !revision.allowsPlan(request.planCode().name())
        || ineligibility(officeId, revision, now) != null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Offer offer = draft(owner, request.planCode(), revision, now);
    if (request.monthlyAmountWon() != offer.monthlyAmountWon()
        || request.firstPaymentAmountWon() != offer.firstPaymentAmountWon()
        || request.discountPercent() != offer.discountPercent()
        || request.freeMonths() != offer.freeMonths()
        || request.memberLimit() != offer.memberLimit()
        || !offer.termsVersion().equals(request.termsVersion())
        || !offer.termsContentHash().equals(request.termsContentHash())
        || !offer.statementHash().equals(request.statementHash())) {
      throw new BusinessException(ErrorCode.CONSENT_TERMS_MISMATCH);
    }
    boolean contractV2 = CONTRACT_STATEMENT_VERSION_V2.equals(offer.statementVersion());
    String contractRefundCode = refundAckCode(contractV2, request.refundTermsAcknowledged());
    String contractPrimaryCode =
        contractV2 ? LaunchPromotionStatementV2.CHECK_FIRST_PAYMENT_V2_CODE : null;
    UUID quoteId = UUID.randomUUID();
    jdbc.sql(
            """
            INSERT INTO billing_flat_rate_quote
              (id, office_id, quoted_by_membership_id, plan_code, price_revision, occupied_seats,
               total_amount_won, vat_amount_won, quoted_at, expires_at, accepted_at)
            VALUES (:id, :office, :membership, :plan, :revision, :occupied, :total, :vat, :now,
                    :expires, :now)
            """)
        .param("id", quoteId)
        .param("office", officeId)
        .param("membership", owner.membershipId())
        .param("plan", offer.planCode().name())
        .param("revision", offer.priceRevision())
        .param("occupied", offer.occupiedSeats())
        .param("total", offer.monthlyAmountWon())
        .param("vat", offer.vatAmountWon())
        .param("now", Timestamp.from(now))
        .param("expires", Timestamp.from(now.plus(15, ChronoUnit.MINUTES)))
        .update();
    jdbc.sql(
            """
            INSERT INTO billing_flat_rate_contract (id, office_id, kind, quote_id,
                confirmed_by_membership_id, confirmed_by_user_id, seat_revision, plan_code,
                price_revision, member_limit, occupied_seats, monthly_amount_won, vat_amount_won,
                vat_rate_bp, terms_code, terms_version, terms_content_hash, statement_version,
                statement_text, statement_hash, first_charge_eligible_at, confirmed_at, status,
                promotion_policy_revision_id, promotion_discount_percent,
                promotion_first_amount_won, promotion_first_vat_amount_won, promotion_free_months,
                promotion_first_payment_deadline_at, refund_terms_ack_code,
                refund_terms_acknowledged_at, primary_ack_code, primary_acknowledged_at)
            SELECT :id, :office, :kind, q.id, :membership, :user, NULL, q.plan_code,
                   q.price_revision, p.member_limit, q.occupied_seats, q.total_amount_won,
                   q.vat_amount_won, p.vat_rate_bp, p.terms_code, p.terms_version,
                   p.terms_content_hash, :version, :statement, :hash, NULL, :now,
                   'AWAITING_PROMOTION_FIRST_PAYMENT', :policy, :discount, :first, :firstVat,
                   :freeMonths, CAST(:deadline AS timestamptz), CAST(:ackCode AS text),
                   CAST(:ackAt AS timestamptz), CAST(:primaryCode AS text),
                   CAST(:primaryAt AS timestamptz)
              FROM billing_flat_rate_quote q
              JOIN billing_flat_rate_price_version p
                ON (p.plan_code, p.revision) = (q.plan_code, q.price_revision)
             WHERE q.id = :quote AND q.office_id = :office
            """)
        .param("id", UUID.randomUUID())
        .param("office", officeId)
        .param("kind", KIND)
        .param("quote", quoteId)
        .param("membership", owner.membershipId())
        .param("user", owner.userId())
        .param("version", offer.statementVersion())
        .param("statement", offer.statement())
        .param("hash", offer.statementHash())
        .param("now", Timestamp.from(now))
        .param("policy", revision.id())
        .param("discount", offer.discountPercent())
        .param("first", offer.firstPaymentAmountWon())
        .param("firstVat", offer.firstPaymentVatAmountWon())
        .param("freeMonths", offer.freeMonths())
        .param(
            "deadline",
            revision.firstPaymentDeadlineAt() == null
                ? null
                : Timestamp.from(revision.firstPaymentDeadlineAt()),
            java.sql.Types.TIMESTAMP)
        .param("ackCode", contractRefundCode, java.sql.Types.VARCHAR)
        .param(
            "ackAt",
            contractRefundCode == null ? null : Timestamp.from(now),
            java.sql.Types.TIMESTAMP)
        .param("primaryCode", contractPrimaryCode, java.sql.Types.VARCHAR)
        .param(
            "primaryAt",
            contractPrimaryCode == null ? null : Timestamp.from(now),
            java.sql.Types.TIMESTAMP)
        .update();
    subscription.markEventRecorded(now);
    return status(owner, null);
  }

  /**
   * 첫 할인 결제 전 계약을 대표가 철회한다. 같은 멱등키 재요청과 이미 철회한 계약의 재요청은 같은 결과를 돌려준다. 철회하면 정원과 등록 신원 1회 판정에서 빠지고,
   * 미결제 청구서는 취소되며, 이 계약의 구매 동의는 철회 기록 때문에 다른 경로에서 다시 쓰이지 않는다.
   */
  @Transactional
  public PromotionStatus withdraw(
      StaffPrincipal owner, WithdrawRequest request, String idempotencyKey) {
    requireOwner(owner);
    if (request == null || request.contractId() == null || !request.confirmed()) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    return idempotency.execute(
        owner,
        WITHDRAW_OPERATION,
        idempotencyKey,
        mapper.valueToTree(request),
        PromotionStatus.class,
        200,
        () -> {
          withdrawOnce(
              owner.officeId(),
              request.contractId(),
              new Withdrawal("OWNER_REQUEST", owner.membershipId(), owner.userId(), null, null));
          return status(owner, null);
        });
  }

  /** 운영자 결정으로 첫 할인 결제 전 계약을 철회한다. 권한·단계 인증·감사 기록은 호출자가 맡는다. 새로 철회했으면 참, 이미 철회돼 있었으면 거짓이다. */
  @Transactional
  public boolean withdrawByOperator(UUID contractId, long operatorId, String note) {
    long officeId =
        jdbc.sql("SELECT office_id FROM billing_flat_rate_contract WHERE id = :id AND kind = :kind")
            .param("id", contractId)
            .param("kind", KIND)
            .query(Long.class)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    return withdrawOnce(
        officeId, contractId, new Withdrawal("OPERATOR_DECISION", null, null, operatorId, note));
  }

  private boolean withdrawOnce(long officeId, UUID contractId, Withdrawal actor) {
    locks.lockForTransaction("billing:office-subscription:" + officeId);
    Subscription subscription = context.requireSubscription(officeId);
    locks.lockForTransaction("billing:subscription:" + subscription.getId());
    StoredContract contract =
        storedContract(officeId)
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    if (!contract.contractId().equals(contractId)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    if (contract.withdrawn()) {
      return false;
    }
    if (contract.benefitRecorded()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (paymentInProgress(subscription.getId())) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    if (approvedWithoutBenefit(officeId, subscription.getId())) {
      throw BusinessException.withDetails(
          ErrorCode.INVALID_TRANSITION,
          Map.of(
              "reason",
              "FIRST_PAYMENT_APPROVED_AFTER_END",
              "reasonText",
              "구독이 끝난 뒤 첫 결제가 승인돼 환불로 처리하는 계약이라 철회할 수 없습니다."));
    }
    Instant now = now();
    jdbc.sql(
            """
            INSERT INTO billing_launch_paid_promotion_withdrawal
                (contract_id, office_id, reason, withdrawn_by_membership_id, withdrawn_by_user_id,
                 withdrawn_by_operator_id, note)
            VALUES (:contract, :office, :reason, :membership, :user, :operator, :note)
            """)
        .param("contract", contractId)
        .param("office", officeId)
        .param("reason", actor.reason())
        .param("membership", actor.membershipId(), java.sql.Types.BIGINT)
        .param("user", actor.userId(), java.sql.Types.BIGINT)
        .param("operator", actor.operatorId(), java.sql.Types.BIGINT)
        .param("note", actor.note(), java.sql.Types.VARCHAR)
        .update();
    jdbc.sql(
            """
            UPDATE billing_invoice SET status = 'CANCELLED', next_retry_at = NULL
             WHERE subscription_id = :subscription AND invoice_kind = 'SUBSCRIPTION'
               AND status IN ('UNBILLED', 'FAILED')
            """)
        .param("subscription", subscription.getId())
        .update();
    // 철회 기록 자체가 이 계약에 묶인 구매 동의를 무효로 만든다(ConsentChecker, 구독 현황 조회).
    // 대표 본인이 철회하면 기존 구매 동의 철회와 같은 방식으로 본인 명의의 동의 안 함 기록도 남긴다.
    // 운영자 철회는 고객 명의의 동의 기록을 만들지 않고 철회 행에 운영자와 사유만 남긴다.
    if (actor.operatorId() == null) {
      consentWithdrawals.record(subscription, now);
    }
    subscription.markEventRecorded(now);
    return true;
  }

  @Transactional
  public PromotionStatus consent(
      StaffPrincipal owner, ConsentRequest request, String idempotencyKey) {
    requireOwner(owner);
    if (request == null || request.contractId() == null || !request.confirmed()) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    return idempotency.execute(
        owner,
        CONSENT_OPERATION,
        idempotencyKey,
        mapper.valueToTree(request),
        PromotionStatus.class,
        200,
        () -> consentOnce(owner, request));
  }

  private PromotionStatus consentOnce(StaffPrincipal owner, ConsentRequest request) {
    long officeId = owner.officeId();
    locks.lockForTransaction("billing:office-subscription:" + officeId);
    StoredContract contract =
        storedContract(officeId)
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    if (!contract.contractId().equals(request.contractId())) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    if (contract.withdrawn()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Subscription subscription = context.requireSubscription(officeId);
    locks.lockForTransaction("billing:subscription:" + subscription.getId());
    context.lockOpeningForTransaction(officeId);
    locks.lockForTransaction(BillingKeyService.lockKey(officeId));
    context.requireOfficeNotRevoked(officeId);
    boolean reconsent = paidStatus(subscription) && contract.benefitRecorded();
    Instant now = now();
    boolean renewalConsentWindow = reconsent && renewalConsentWindow(contract, now);
    if (renewalConsentWindow && renewalStopped(subscription)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (!reconsent
        && (!openFor(officeId) || subscription.getStatus() != SubscriptionStatus.PRE_PAYMENT)) {
      throw new BusinessException(
          openFor(officeId) ? ErrorCode.INVALID_TRANSITION : ErrorCode.FEATURE_NOT_OPEN);
    }
    if (!open(officeId)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Optional<PaidConsent> existing = latestConsent(contract.contractId());
    boolean existingCurrent =
        existing.filter(c -> current(subscription, c, contract.confirmedAt())).isPresent()
            && !BillingQueryRepository.repaymentNeedsNewConsent(jdbc, subscription.getId(), now)
            && (!renewalConsentWindow
                || BillingQueryRepository.hasLaunchRenewalConsent(jdbc, contract.contractId()));
    boolean renewalV2 = renewalConsentWindow && statementV2;
    boolean firstPurchaseV2 = !reconsent && statementV2;
    boolean v2Checks = renewalV2 || firstPurchaseV2;
    if (existingCurrent
        && existing.get().termsVersion().equals(request.termsVersion())
        && existing.get().statementHash().equals(request.statementHash())
        && request.monthlyAmountWon() == contract.monthlyAmountWon()
        && request.firstPaymentAmountWon() == contract.firstPaymentAmountWon()
        && (!v2Checks || acknowledged(request.refundTermsAcknowledged()))
        && customers
            .findByOfficeId(officeId)
            .filter(BillingCustomer::hasBillingKey)
            .filter(this::chargeable)
            .filter(card -> readForThisCard(request, card))
            .isPresent()) {
      return status(owner, null);
    }
    TermsVersionView inForce =
        terms
            .findInForceByCode(PurchaseConsentService.PURCHASE_TERMS_CODE)
            .orElseThrow(() -> new BusinessException(ErrorCode.FEATURE_NOT_OPEN));
    if (!inForce.version().equals(request.termsVersion())
        || !termsCoverContract(inForce.version(), contract.termsVersion())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    BillingCustomer customer =
        customers
            .findByOfficeId(officeId)
            .filter(BillingCustomer::hasBillingKey)
            .orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED));
    if (!chargeable(customer)) {
      throw new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED);
    }
    if (firstPurchaseV2 && !firstPurchaseFreeMonthsSupported(contract)) {
      throw new BusinessException(ErrorCode.CONSENT_TERMS_MISMATCH);
    }
    if (v2Checks && !acknowledged(request.refundTermsAcknowledged())) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    String statement;
    if (renewalV2) {
      statement =
          renewalConsentStatementV2(
              contract, inForce.version(), customer.getCardIssuer(), customer.trustedLastFour());
    } else if (renewalConsentWindow) {
      statement =
          renewalConsentStatement(
              contract, inForce.version(), customer.getCardIssuer(), customer.trustedLastFour());
    } else if (firstPurchaseV2) {
      statement =
          consentStatementV2(
              contract,
              inForce.version(),
              customer.getCardIssuer(),
              customer.trustedLastFour(),
              previewFirstNormalChargeAt(now, contract.freeMonths()));
    } else {
      statement = consentStatement(contract, inForce.version(), reconsent);
    }
    String primaryCode =
        renewalV2
            ? LaunchPromotionStatementV2.CHECK_CONVERSION_V2_CODE
            : firstPurchaseV2 ? LaunchPromotionStatementV2.CHECK_FIRST_PAYMENT_V2_CODE : null;
    String refundCode = refundAckCode(v2Checks, request.refundTermsAcknowledged());
    if (request.monthlyAmountWon() != contract.monthlyAmountWon()
        || request.firstPaymentAmountWon() != contract.firstPaymentAmountWon()
        || !FlatRateContractService.sha256(statement).equals(request.statementHash())
        || !readForThisCard(request, customer)) {
      throw new BusinessException(ErrorCode.CONSENT_TERMS_MISMATCH);
    }
    if (existingCurrent
        && (existing.get().termsVersion().equals(request.termsVersion())
            || (!renewalConsentWindow
                && BillingQueryRepository.hasUnsettledLaunchRenewalConsent(
                    jdbc, contract.contractId())))) {
      return status(owner, null);
    }
    VerifiedEmailRequirement.require(jdbc, owner.userId());
    int members = context.billableMembers(officeId);
    if (members > contract.memberLimit()) {
      throw new BusinessException(ErrorCode.OFFICE_SEAT_LIMIT_EXCEEDED);
    }
    Instant periodEnd = BillingPeriods.boundary(now, 1);
    TermsAgreement agreement =
        termsAgreements.save(
            TermsAgreement.recordForOffice(
                owner.userId(),
                officeId,
                PurchaseConsentService.PURCHASE_TERMS_CODE,
                inForce.version(),
                true,
                ConsentPath.PURCHASE_CONSENT,
                now));
    SubscriptionPurchaseConsent legacy =
        consents.saveAndFlush(
            SubscriptionPurchaseConsent.record(
                subscription.getId(),
                owner.userId(),
                agreement.getId(),
                PlanCode.PERSONAL.name().equals(contract.planCode())
                    ? SubscriptionPlan.SOLO
                    : SubscriptionPlan.TEAM,
                members,
                contract.monthlyAmountWon(),
                contract.vatAmountWon(),
                contract.monthlyAmountWon(),
                now,
                periodEnd,
                periodEnd,
                true,
                now));
    jdbc.sql(
            """
            INSERT INTO billing_flat_rate_paid_consent (id, contract_id, office_id, subscription_id,
                consented_by_membership_id, consented_by_user_id, terms_agreement_id,
                purchase_consent_id, billing_key_environment, statement_version, statement_text,
                statement_hash, charge_not_before, recorded_at, refund_terms_ack_code,
                refund_terms_acknowledged_at, primary_ack_code, primary_acknowledged_at)
            VALUES (:id, :contract, :office, :subscription, :membership, :user, :agreement,
                :legacy, :environment, :version, :statement, :hash, :notBefore, :now,
                CAST(:ackCode AS text), CAST(:ackAt AS timestamptz), CAST(:primaryCode AS text),
                CAST(:primaryAt AS timestamptz))
            """)
        .param("id", UUID.randomUUID())
        .param("contract", contract.contractId())
        .param("office", officeId)
        .param("subscription", subscription.getId())
        .param("membership", owner.membershipId())
        .param("user", owner.userId())
        .param("agreement", agreement.getId())
        .param("legacy", legacy.getId())
        .param("environment", customer.billingKeyProvenance().environment().name())
        .param("version", consentStatementVersion(reconsent, renewalConsentWindow))
        .param("statement", statement)
        .param("hash", FlatRateContractService.sha256(statement))
        .param("notBefore", Timestamp.from(contract.confirmedAt()))
        .param("now", Timestamp.from(now))
        .param("ackCode", refundCode, java.sql.Types.VARCHAR)
        .param("ackAt", refundCode == null ? null : Timestamp.from(now), java.sql.Types.TIMESTAMP)
        .param("primaryCode", primaryCode, java.sql.Types.VARCHAR)
        .param(
            "primaryAt", primaryCode == null ? null : Timestamp.from(now), java.sql.Types.TIMESTAMP)
        .update();
    subscription.markEventRecorded(now);
    if (renewalConsentWindow && noticeDispatcher != null) {
      noticeDispatcher.launchRenewalConsentRecorded(
          officeId, contract.freePeriodEndsAt(), contract.monthlyAmountWon());
    }
    return status(owner, null);
  }

  private static boolean readForThisCard(ConsentRequest request, BillingCustomer customer) {
    return request.expectedCardRegisteredAt() == null
        ? customer.trustedLastFour() != null
        : request
            .expectedCardRegisteredAt()
            .toInstant()
            .equals(customer.getBillingKeyRegisteredAt());
  }

  @Autowired(required = false)
  void setNoticeDispatcher(BillingNoticeDispatcher noticeDispatcher) {
    this.noticeDispatcher = noticeDispatcher;
  }

  private String consentStatementVersion(boolean reconsent, boolean renewalConsentWindow) {
    if (renewalConsentWindow && statementV2) {
      return RENEWAL_CONSENT_STATEMENT_VERSION_V2;
    }
    if (reconsent) {
      return RECONSENT_STATEMENT_VERSION;
    }
    return statementV2 ? CONSENT_STATEMENT_VERSION_V2 : CONSENT_STATEMENT_VERSION;
  }

  private PromotionStatus contractStatus(long officeId, StoredContract contract, Instant now) {
    Subscription subscription = context.requireSubscription(officeId);
    Optional<BillingCustomer> readyCard =
        customers
            .findByOfficeId(officeId)
            .filter(BillingCustomer::hasBillingKey)
            .filter(this::chargeable);
    boolean cardReady = readyCard.isPresent();
    Optional<PaidConsent> consent = latestConsent(contract.contractId());
    boolean consentCurrent =
        consent.filter(c -> current(subscription, c, contract.confirmedAt())).isPresent();
    boolean paid = paidStatus(subscription);
    boolean reconsent = contract.benefitRecorded() && paid;
    boolean renewalConsentWindow = reconsent && renewalConsentWindow(contract, now);
    boolean renewalStopped = renewalConsentWindow && renewalStopped(subscription);
    boolean renewalConsentRecorded =
        reconsent && BillingQueryRepository.hasLaunchRenewalConsent(jdbc, contract.contractId());
    if (renewalConsentWindow) {
      consentCurrent &= renewalConsentRecorded;
    }
    consentCurrent &=
        !BillingQueryRepository.repaymentNeedsNewConsent(jdbc, subscription.getId(), now);
    String termsVersion =
        terms
            .findInForceByCode(PurchaseConsentService.PURCHASE_TERMS_CODE)
            .map(TermsVersionView::version)
            .orElse(contract.termsVersion());
    boolean renewalStatement = renewalConsentWindow && readyCard.isPresent();
    boolean firstPurchaseV2 = statementV2 && !reconsent;
    String statement;
    List<CheckItem> checkItems = null;
    if (renewalStopped) {
      statement = null;
    } else if (renewalStatement && statementV2) {
      statement =
          readyCard
              .map(
                  card ->
                      renewalConsentStatementV2(
                          contract, termsVersion, card.getCardIssuer(), card.trustedLastFour()))
              .orElse(null);
      checkItems = LaunchPromotionStatementV2.conversionChecks();
    } else if (renewalStatement) {
      BillingCustomer card = readyCard.get();
      statement =
          renewalConsentStatement(
              contract, termsVersion, card.getCardIssuer(), card.trustedLastFour());
    } else if (firstPurchaseV2) {
      statement =
          readyCard
              .filter(card -> firstPurchaseFreeMonthsSupported(contract))
              .map(
                  card ->
                      consentStatementV2(
                          contract,
                          termsVersion,
                          card.getCardIssuer(),
                          card.trustedLastFour(),
                          previewFirstNormalChargeAt(now, contract.freeMonths())))
              .orElse(null);
      checkItems = LaunchPromotionStatementV2.firstPaymentChecks();
    } else {
      statement = consentStatement(contract, termsVersion, reconsent);
    }
    PaidConsent kept = consentCurrent && (reconsent || cardReady) ? consent.orElseThrow() : null;
    String shownVersion = consentStatementVersion(reconsent, renewalStatement);
    ConsentView consentView =
        new ConsentView(
            kept == null ? termsVersion : kept.termsVersion(),
            kept == null ? shownVersion : kept.statementVersion(),
            kept == null ? statement : kept.statement(),
            kept != null
                ? kept.statementHash()
                : statement == null ? null : FlatRateContractService.sha256(statement),
            consentCurrent,
            consent.map(PaidConsent::recordedAt).map(r -> toDisplayOffset(r)).orElse(null),
            kept == null || kept.statementVersion().equals(shownVersion) ? checkItems : null,
            readyCard
                .map(BillingCustomer::getBillingKeyRegisteredAt)
                .map(registered -> toDisplayOffset(registered))
                .orElse(null));
    Snapshot snapshot = policies.snapshot(now);
    Policy policy =
        policies
            .find(contract.policyRevisionId())
            .map(
                revision ->
                    Policy.contracted(revision, snapshot, contract.firstPaymentDeadlineAt()))
            .orElse(null);
    State state;
    Reason reason = null;
    ScheduleView schedule;
    if (contract.closedByRefund()) {
      schedule =
          contract.benefitRecorded()
              ? ScheduleView.confirmed(contract, false)
              : ScheduleView.preview(
                  LaunchPaidPromotionSchedule.schedule(now, contract.freeMonths()));
      state = State.NOT_AVAILABLE;
      reason = Reason.CLOSED_BY_REFUND;
    } else if (contract.benefitRecorded()) {
      schedule = ScheduleView.confirmed(contract, renewalConsentRecorded);
      if (now.isBefore(contract.paidPeriodEndsAt())) {
        state = State.PAID_PERIOD;
      } else if (now.isBefore(contract.freePeriodEndsAt())) {
        state = State.FREE_PERIOD;
      } else {
        state = State.NORMAL_BILLING;
      }
    } else {
      schedule =
          ScheduleView.preview(LaunchPaidPromotionSchedule.schedule(now, contract.freeMonths()));
      if (contract.withdrawn()) {
        state = State.NOT_AVAILABLE;
        reason = Reason.WITHDRAWN;
      } else if (!openFor(officeId)) {
        state = State.NOT_AVAILABLE;
        reason = Reason.FEATURE_OFF;
      } else if (subscription.getStatus() != SubscriptionStatus.PRE_PAYMENT) {
        state = State.NOT_AVAILABLE;
        reason = Reason.SUBSCRIPTION_NOT_ELIGIBLE;
      } else if (!open(officeId)) {
        state = State.NOT_AVAILABLE;
        reason = Reason.FIRST_PAYMENT_CLOSED;
      } else if (paymentInProgress(subscription.getId())) {
        state = State.PAYMENT_VERIFYING;
      } else if (!cardReady) {
        state = State.CARD_REQUIRED;
      } else if (consentCurrent) {
        state = State.READY_FOR_FIRST_PAYMENT;
      } else {
        state = State.READY_FOR_CONSENT;
      }
    }
    return new PromotionStatus(
        openFor(officeId),
        state,
        reason == null ? null : reason.name(),
        policy,
        null,
        null,
        contract.view(),
        consentView,
        schedule,
        cardReady,
        reconsent && !consentCurrent && !contract.closedByRefund() && !renewalStopped,
        true);
  }

  /** 새 접수에만 적용한다. 기존 계약은 확정 시 저장한 조건으로 동의와 갱신을 진행한다. */
  public boolean supportsPolicyFreeMonths(int freeMonths) {
    return statementV2
        ? LaunchPromotionStatementV2.supportsFirstPurchase(freeMonths)
        : freeMonths >= 0 && freeMonths <= 12;
  }

  private Offer draft(StaffPrincipal owner, PlanCode plan, Revision revision, Instant now) {
    long officeId = owner.officeId();
    if (!supportsPolicyFreeMonths(revision.freeMonths())) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    String currentTerms =
        terms
            .findInForceByCode(PurchaseConsentService.PURCHASE_TERMS_CODE)
            .orElseThrow(() -> new BusinessException(ErrorCode.FEATURE_NOT_OPEN))
            .version();
    Price price =
        jdbc.sql(
                """
                SELECT p.revision, p.member_limit, p.displayed_monthly_amount_won, p.vat_rate_bp,
                       p.vat_included, p.terms_version, p.terms_content_hash, t.document_url,
                       t.content_hash = p.terms_content_hash AS hash_matches, sp.display_name
                  FROM billing_flat_rate_price_version p
                  JOIN terms_catalog t
                    ON t.terms_code = p.terms_code AND t.terms_version = p.terms_version
                  JOIN billing_seat_plan sp ON sp.code = p.plan_code
                 WHERE p.plan_code = :plan AND p.effective_at <= :now
                 ORDER BY p.effective_at DESC, p.revision DESC LIMIT 1
                """)
            .param("plan", plan.name())
            .param("now", Timestamp.from(now))
            .query(
                (rs, row) ->
                    new Price(
                        rs.getBoolean("hash_matches") && rs.getBoolean("vat_included"),
                        rs.getInt("revision"),
                        rs.getInt("member_limit"),
                        rs.getLong("displayed_monthly_amount_won"),
                        rs.getInt("vat_rate_bp"),
                        rs.getString("terms_version"),
                        rs.getString("terms_content_hash").trim(),
                        rs.getString("document_url"),
                        rs.getString("display_name")))
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.FEATURE_NOT_OPEN));
    if (!price.valid() || !currentTerms.equals(price.termsVersion())) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    long occupied =
        jdbc.sql("SELECT billing_count_office_seats(:office)")
            .param("office", officeId)
            .query(Long.class)
            .single();
    if (occupied < 1) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (occupied > price.memberLimit()) {
      throw new BusinessException(ErrorCode.OFFICE_SEAT_LIMIT_EXCEEDED);
    }
    long monthly = price.monthlyAmountWon();
    long vat = LaunchPaidPromotionSchedule.vatIncluded(monthly, price.vatRateBp());
    long first =
        LaunchPaidPromotionSchedule.firstPaymentAmount(monthly, revision.discountPercent());
    BillingChargeService.requireSupportedPgAmount(first);
    long firstVat = LaunchPaidPromotionSchedule.vatIncluded(first, price.vatRateBp());
    Instant firstNormalChargeAt =
        LaunchPaidPromotionSchedule.schedule(now, revision.freeMonths()).freePeriodEndsAt();
    String statement =
        statementV2
            ? contractStatementV2(
                price.planName(),
                price.memberLimit(),
                monthly,
                vat,
                revision.discountPercent(),
                first,
                firstVat,
                revision.freeMonths(),
                price.termsVersion(),
                firstNormalChargeAt)
            : contractStatement(
                price.planName(),
                price.memberLimit(),
                monthly,
                vat,
                revision.discountPercent(),
                first,
                firstVat,
                revision.freeMonths(),
                price.termsVersion());
    return new Offer(
        revision.id(),
        plan,
        price.planName(),
        price.revision(),
        price.memberLimit(),
        occupied,
        monthly,
        vat,
        true,
        revision.discountPercent(),
        first,
        firstVat,
        monthly - first,
        revision.freeMonths(),
        monthly * revision.freeMonths(),
        price.termsVersion(),
        price.termsContentHash(),
        price.termsUrl(),
        statementV2 ? CONTRACT_STATEMENT_VERSION_V2 : CONTRACT_STATEMENT_VERSION,
        statement,
        FlatRateContractService.sha256(statement),
        statementV2 ? LaunchPromotionStatementV2.firstPaymentChecks() : null);
  }

  private Reason ineligibility(long officeId, Revision revision, Instant now) {
    boolean eligible =
        jdbc.sql("SELECT billing_launch_paid_promotion_office_eligible(:office, :exclude, :at)")
            .param("office", officeId)
            .param("exclude", revision.excludeSpecialTargets())
            .param("at", Timestamp.from(now))
            .query(Boolean.class)
            .single();
    if (eligible) {
      return null;
    }
    return jdbc.sql(
            """
            SELECT
                NOT EXISTS (
                    SELECT FROM office_registration r
                     WHERE r.resulting_office_id = o.id AND r.status = 'APPROVED'
                       AND r.reviewed_at IS NOT NULL AND r.reviewed_at <= :at
                       AND (r.registration_authority, r.real_estate_license_number)
                           = (o.registration_authority, o.real_estate_license_number))
                    AS unverified,
                EXISTS (
                    SELECT FROM billing_launch_paid_promotion_claim c
                     WHERE (c.registration_authority, c.real_estate_license_number)
                           = (o.registration_authority, o.real_estate_license_number))
                    AS claimed,
                :exclude AND EXISTS (
                    SELECT FROM billing_launch_promotion_target t
                     WHERE (t.registration_authority, t.real_estate_license_number)
                           = (o.registration_authority, o.real_estate_license_number))
                    AS special,
                EXISTS (SELECT FROM billing_launch_trial_entitlement WHERE office_id = o.id)
                    OR EXISTS (SELECT FROM promotion_grant WHERE office_id = o.id)
                    OR EXISTS (SELECT FROM billing_start_customer_agreement WHERE office_id = o.id)
                    OR EXISTS (SELECT FROM billing_office_seat_term WHERE office_id = o.id)
                    OR EXISTS (
                        SELECT FROM billing_launch_promotion_enrollment e
                         WHERE (e.office_id = o.id
                                OR (e.registration_authority, e.real_estate_license_number)
                                   = (o.registration_authority, o.real_estate_license_number))
                           AND e.offer <> 'NONE')
                    AS other_benefit
              FROM office o WHERE o.id = :office
            """)
        .param("office", officeId)
        .param("exclude", revision.excludeSpecialTargets())
        .param("at", Timestamp.from(now))
        .query(
            (rs, row) -> {
              if (rs.getBoolean("unverified")) {
                return Reason.REGISTRATION_NOT_VERIFIED;
              }
              if (rs.getBoolean("claimed")) {
                return Reason.ALREADY_CLAIMED;
              }
              if (rs.getBoolean("special")) {
                return Reason.SPECIAL_TARGET;
              }
              if (rs.getBoolean("other_benefit")) {
                return Reason.OTHER_BENEFIT;
              }
              return Reason.SUBSCRIPTION_NOT_ELIGIBLE;
            })
        .optional()
        .orElse(Reason.SUBSCRIPTION_NOT_ELIGIBLE);
  }

  private static Reason closedReason(Snapshot snapshot) {
    return switch (snapshot.status()) {
      case OPEN -> null;
      case NOT_SCHEDULED -> Reason.NOT_SCHEDULED;
      case SCHEDULED -> Reason.NOT_OPEN_YET;
      case FULL -> Reason.CAPACITY_REACHED;
      case PAUSED -> Reason.PAUSED;
      case CLOSED -> Reason.APPLICATION_CLOSED;
      case ENDED -> Reason.ENDED;
    };
  }

  private Optional<StoredContract> storedContract(long officeId) {
    return jdbc.sql(
            """
            SELECT c.id, c.promotion_policy_revision_id, c.confirmed_by_membership_id, c.plan_code,
                   c.price_revision,
                   sp.display_name, c.member_limit, c.monthly_amount_won, c.vat_amount_won,
                   c.promotion_discount_percent, c.promotion_first_amount_won,
                   c.promotion_first_vat_amount_won, c.promotion_free_months, c.terms_version,
                   c.statement_version, c.statement_text, c.statement_hash, c.confirmed_at,
                   b.paid_period_starts_at, b.paid_period_ends_at, b.free_period_ends_at,
                   billing_launch_paid_promotion_first_payment_deadline(c.id)
                       AS first_payment_deadline_at,
                   w.withdrawn_at, x.closed_at
              FROM billing_flat_rate_contract c
              JOIN billing_seat_plan sp ON sp.code = c.plan_code
              LEFT JOIN billing_launch_paid_promotion_benefit b ON b.contract_id = c.id
              LEFT JOIN billing_launch_paid_promotion_withdrawal w ON w.contract_id = c.id
              LEFT JOIN billing_launch_paid_promotion_refund_closure x ON x.contract_id = c.id
             WHERE c.office_id = :office AND c.kind = 'LAUNCH_PAID_PROMOTION'
            """)
        .param("office", officeId)
        .query(
            (rs, row) ->
                new StoredContract(
                    rs.getObject("id", UUID.class),
                    rs.getLong("promotion_policy_revision_id"),
                    rs.getLong("confirmed_by_membership_id"),
                    rs.getString("plan_code"),
                    rs.getString("display_name"),
                    rs.getInt("price_revision"),
                    rs.getInt("member_limit"),
                    rs.getLong("monthly_amount_won"),
                    rs.getLong("vat_amount_won"),
                    rs.getInt("promotion_discount_percent"),
                    rs.getLong("promotion_first_amount_won"),
                    rs.getLong("promotion_first_vat_amount_won"),
                    rs.getInt("promotion_free_months"),
                    rs.getString("terms_version"),
                    rs.getString("statement_version"),
                    rs.getString("statement_text"),
                    rs.getString("statement_hash").trim(),
                    instant(rs, "confirmed_at"),
                    instant(rs, "paid_period_starts_at"),
                    instant(rs, "paid_period_ends_at"),
                    instant(rs, "free_period_ends_at"),
                    instant(rs, "first_payment_deadline_at"),
                    instant(rs, "withdrawn_at"),
                    instant(rs, "closed_at")))
        .optional();
  }

  private boolean open(long officeId) {
    return jdbc.sql("SELECT billing_launch_paid_promotion_open(:office)")
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  private boolean approvedWithoutBenefit(long officeId, long subscriptionId) {
    return jdbc.sql(
            """
            SELECT EXISTS (SELECT FROM billing_invoice
                            WHERE invoice_kind = 'SUBSCRIPTION' AND paid_at IS NOT NULL
                              AND (office_id = :office OR subscription_id = :subscription))
            """)
        .param("office", officeId)
        .param("subscription", subscriptionId)
        .query(Boolean.class)
        .single();
  }

  private boolean paymentInProgress(long subscriptionId) {
    return new HeldChargeOrders(jdbc).onSubscription(subscriptionId)
        || jdbc.sql(
                """
                SELECT EXISTS (SELECT FROM billing_invoice
                                WHERE subscription_id = :subscription
                                  AND status IN ('PROCESSING', 'VERIFYING'))
                """)
            .param("subscription", subscriptionId)
            .query(Boolean.class)
            .single();
  }

  private boolean termsCoverContract(String agreedVersion, String contractVersion) {
    return agreedVersion.equals(contractVersion)
        || jdbc.sql(
                """
                SELECT EXISTS (
                    SELECT FROM terms_catalog agreed JOIN terms_catalog bound
                        ON bound.terms_code = agreed.terms_code
                     WHERE agreed.terms_code = :code AND agreed.terms_version = :agreed
                       AND bound.terms_version = :bound
                       AND agreed.effective_at > bound.effective_at)
                """)
            .param("code", PurchaseConsentService.PURCHASE_TERMS_CODE)
            .param("agreed", agreedVersion)
            .param("bound", contractVersion)
            .query(Boolean.class)
            .single();
  }

  private boolean cardReady(long officeId) {
    return customers
        .findByOfficeId(officeId)
        .filter(BillingCustomer::hasBillingKey)
        .map(this::chargeable)
        .orElse(false);
  }

  private boolean chargeable(BillingCustomer customer) {
    PgProvenance provenance = customer.billingKeyProvenance();
    return FlatRatePaidConversionService.cardAccepted(provenance, requireLiveCard)
        && router.forRecorded(provenance, PgAccess.CHARGE).isUsable();
  }

  private boolean current(Subscription subscription, PaidConsent paid, Instant notBefore) {
    return !paid.recordedAt().isBefore(notBefore)
        && terms.isAgreementCurrent(PurchaseConsentService.PURCHASE_TERMS_CODE, paid.termsVersion())
        && consents
            .findFirstBySubscriptionIdOrderByIdDesc(subscription.getId())
            .filter(SubscriptionPurchaseConsent::isAgreed)
            .map(c -> c.getId().equals(paid.purchaseConsentId()))
            .orElse(false)
        && (subscription.getStatus() != SubscriptionStatus.PRE_PAYMENT
            || customers
                .findByOfficeId(subscription.getOfficeId())
                .map(BillingCustomer::getBillingKeyRegisteredAt)
                .filter(paid.recordedAt()::isBefore)
                .isEmpty());
  }

  private Optional<PaidConsent> latestConsent(UUID contractId) {
    return jdbc.sql(
            """
            SELECT pc.purchase_consent_id, pc.recorded_at, ta.terms_version,
                   pc.statement_version, pc.statement_text, pc.statement_hash
              FROM billing_flat_rate_paid_consent pc
              JOIN terms_agreement ta ON ta.id = pc.terms_agreement_id
             WHERE pc.contract_id = :contract
             ORDER BY pc.recorded_at DESC LIMIT 1
            """)
        .param("contract", contractId)
        .query(
            (rs, row) ->
                new PaidConsent(
                    rs.getLong("purchase_consent_id"),
                    rs.getTimestamp("recorded_at").toInstant(),
                    rs.getString("terms_version"),
                    rs.getString("statement_version"),
                    rs.getString("statement_text"),
                    rs.getString("statement_hash")))
        .optional();
  }

  private static boolean paidStatus(Subscription subscription) {
    return subscription.getStatus() == SubscriptionStatus.ACTIVE
        || subscription.getStatus() == SubscriptionStatus.PAST_DUE_GRACE
        || subscription.getStatus() == SubscriptionStatus.PAST_DUE_RESTRICTED;
  }

  static String contractStatement(
      String planName,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      int discountPercent,
      long firstAmountWon,
      long firstVatAmountWon,
      int freeMonths,
      String termsVersion) {
    return contractStatementWithTail(
        planName,
        memberLimit,
        monthlyAmountWon,
        vatAmountWon,
        discountPercent,
        firstAmountWon,
        firstVatAmountWon,
        freeMonths,
        termsVersion,
        CANCELLATION_REFUND_NOTICE);
  }

  static String contractStatementV2(
      String planName,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      int discountPercent,
      long firstAmountWon,
      long firstVatAmountWon,
      int freeMonths,
      String termsVersion,
      Instant firstNormalChargeAt) {
    String firstNormalChargeDate = displayDay(firstNormalChargeAt);
    return LaunchPromotionStatementV2.render(
        freeMonths == 0
            ? LaunchPromotionStatementV2.CONTRACT_V2_TEMPLATE_NO_FREE_MONTHS
            : LaunchPromotionStatementV2.CONTRACT_V2_TEMPLATE,
        Map.ofEntries(
            Map.entry("요금제명", planName),
            Map.entry("정원", String.valueOf(memberLimit)),
            Map.entry("정상가", won(monthlyAmountWon)),
            Map.entry("정상가 VAT", won(vatAmountWon)),
            Map.entry("할인율", String.valueOf(discountPercent)),
            Map.entry("첫 결제 금액", won(firstAmountWon)),
            Map.entry("첫 결제 VAT", won(firstVatAmountWon)),
            Map.entry("무료 개월", String.valueOf(freeMonths)),
            Map.entry("약관 버전", termsVersion),
            Map.entry("정상가 첫 결제 예정일", firstNormalChargeDate),
            Map.entry("구독 종료 예정일", firstNormalChargeDate),
            Map.entry("해지·환불 고지", CANCELLATION_REFUND_NOTICE)));
  }

  static String consentStatementV2(
      StoredContract contract,
      String termsVersion,
      String cardIssuer,
      String cardLast4,
      Instant firstNormalChargeAt) {
    if (!firstPurchaseFreeMonthsSupported(contract)) {
      throw new IllegalStateException("unsupported free period for first purchase consent V2");
    }
    String lastFour = BillingCustomer.fullLastFour(cardLast4);
    return LaunchPromotionStatementV2.render(
        LaunchPromotionStatementV2.firstPurchaseTemplate(!blank(cardIssuer), lastFour != null),
        Map.ofEntries(
            Map.entry("요금제명", contract.planName()),
            Map.entry("정원", String.valueOf(contract.memberLimit())),
            Map.entry("카드사", blank(cardIssuer) ? "" : cardIssuer),
            Map.entry("끝 4자리", lastFour == null ? "" : lastFour),
            Map.entry("첫 결제 금액", won(contract.firstPaymentAmountWon())),
            Map.entry("첫 결제 VAT", won(contract.firstPaymentVatAmountWon())),
            Map.entry("정상가", won(contract.monthlyAmountWon())),
            Map.entry("할인율", String.valueOf(contract.discountPercent())),
            Map.entry("무료 개월", String.valueOf(contract.freeMonths())),
            Map.entry("정상가 VAT", won(contract.vatAmountWon())),
            Map.entry("정상가 첫 결제 예정일", displayDay(firstNormalChargeAt)),
            Map.entry("해지·환불 고지", CANCELLATION_REFUND_NOTICE),
            Map.entry("약관 버전", termsVersion)));
  }

  private static String won(long amount) {
    return String.format(Locale.KOREA, "%,d", amount);
  }

  private static String displayDay(Instant instant) {
    ZonedDateTime day = toDisplay(instant);
    return String.format(
        Locale.KOREA, "%d년 %d월 %d일", day.getYear(), day.getMonthValue(), day.getDayOfMonth());
  }

  private static String contractStatementWithTail(
      String planName,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      int discountPercent,
      long firstAmountWon,
      long firstVatAmountWon,
      int freeMonths,
      String termsVersion,
      String tail) {
    String free =
        freeMonths == 0
            ? " 첫 유료 1개월이 끝나면 이어서"
            : String.format(
                Locale.KOREA,
                " 첫 유료 1개월이 끝난 뒤 이어지는 %d개월은 이용료를 청구하지 않고 업무 이용을 그대로 유지하며, 무료 기간이 끝나면",
                freeMonths);
    return String.format(
        Locale.KOREA,
        "%s 정액 요금제(업무 이용 정원 %d명) 출시 유료 프로모션 계약을 확정합니다. 정상 월 이용료는 %,d원(부가가치세 %,d원 포함)입니다."
            + " 첫 1개월은 정상 월 이용료에서 %d%% 할인한 %,d원(부가가치세 %,d원 포함)을 결제합니다.%s 이 계약의 정상 월 이용료"
            + " %,d원으로 전환됩니다. 최초 정상 요금 전환은 예정일 전 30일 이내에 따로 동의해야 월 단위로 자동 갱신됩니다."
            + " 유료 기간과 무료 기간은 첫 결제가 승인된 시각부터 한국 시간 달력의 같은 날짜로"
            + " 계산하고, 그 날짜가 없는 달은 그달 말일로 맞춥니다. 가입비는 없습니다. 이 혜택은 중개사무소 등록 신원마다 한 번만 받을 수 있습니다."
            + " 구독 구매 약관 %s에 동의합니다. 이 확정으로 결제가 실행되지 않습니다. 이용을 시작하려면 이 확정 뒤 자동 갱신 결제에 따로 동의하고"
            + " 첫 결제를 직접 승인해야 하며, 첫 결제가 성공하기 전에는 이용이 시작되지 않고 어떤 금액도 청구되지 않습니다. %s",
        planName,
        memberLimit,
        monthlyAmountWon,
        vatAmountWon,
        discountPercent,
        firstAmountWon,
        firstVatAmountWon,
        free,
        monthlyAmountWon,
        termsVersion,
        tail);
  }

  static String consentStatement(StoredContract contract, String termsVersion, boolean reconsent) {
    if (reconsent) {
      return String.format(
          Locale.KOREA,
          "%s 정액 요금제(업무 이용 정원 %d명)를 출시 유료 프로모션으로 이용 중인 사무소입니다. 대표 변경 등으로 철회된 구독 구매 동의를 다시 받습니다."
              + " 요금, 정원과 혜택 일정은 그대로이며 무료 기간이 끝난 뒤의 정상 월 이용료는 %,d원(부가가치세 %,d원 포함)입니다. 이 동의만으로"
              + " 결제가 실행되지는 않으며, 최초 정상 요금으로 전환하려면 예정일 전 30일 이내에 따로 동의해야 합니다."
              + " %s 구독 구매 약관 %s에 동의합니다.",
          contract.planName(),
          contract.memberLimit(),
          contract.monthlyAmountWon(),
          contract.vatAmountWon(),
          CANCELLATION_REFUND_NOTICE,
          termsVersion);
    }
    String free =
        contract.freeMonths() == 0
            ? " 첫 유료 1개월이 끝나는 시각부터"
            : String.format(
                Locale.KOREA,
                " 첫 유료 1개월이 끝나면 이어서 %d개월은 이용료를 청구하지 않으며 업무 이용은 그대로 유지됩니다. 무료 기간이 끝나는 시각부터",
                contract.freeMonths());
    return String.format(
        Locale.KOREA,
        "출시 유료 프로모션으로 %s 정액 요금제(업무 이용 정원 %d명) 자동 갱신 결제에 동의합니다. 첫 결제를 직접 승인하면 등록한 카드로 %,d원(부가가치세"
            + " %,d원 포함, 정상 월 이용료 %,d원에서 %d%% 할인)이 결제되고 그때부터 1개월간 유료 이용이 시작됩니다.%s 정상 월 이용료"
            + " %,d원(부가가치세 %,d원 포함)이 적용됩니다. 최초 정상 요금 전환은 예정일 전 30일 이내에 따로 동의해야 등록 카드로 월 단위 자동"
            + " 갱신합니다. 이 동의만으로 결제가 실행되지는 않으며, 첫 결제가 성공하기 전에는 이용이 시작되지 않습니다. %s 구독 구매 약관 %s에 동의합니다.",
        contract.planName(),
        contract.memberLimit(),
        contract.firstPaymentAmountWon(),
        contract.firstPaymentVatAmountWon(),
        contract.monthlyAmountWon(),
        contract.discountPercent(),
        free,
        contract.monthlyAmountWon(),
        contract.vatAmountWon(),
        CANCELLATION_REFUND_NOTICE,
        termsVersion);
  }

  private boolean renewalStopped(Subscription subscription) {
    return new LateFirstPayments(jdbc).stopsRenewal(subscription.getId());
  }

  private static boolean renewalConsentWindow(StoredContract contract, Instant now) {
    return !now.isBefore(renewalConsentOpensAt(contract))
        && now.isBefore(contract.freePeriodEndsAt());
  }

  private static Instant renewalConsentOpensAt(StoredContract contract) {
    return contract.freePeriodEndsAt().minus(RENEWAL_CONSENT_DAYS, ChronoUnit.DAYS);
  }

  static String renewalConsentStatement(
      StoredContract contract, String termsVersion, String cardIssuer, String cardLast4) {
    return renewalConsentStatementWithTail(
        contract, termsVersion, cardIssuer, cardLast4, CANCELLATION_REFUND_NOTICE);
  }

  static String renewalConsentStatementV2(
      StoredContract contract, String termsVersion, String cardIssuer, String cardLast4) {
    ZonedDateTime deadline = toDisplay(contract.freePeriodEndsAt());
    long previousAmount = contract.freeMonths() == 0 ? contract.firstPaymentAmountWon() : 0L;
    String lastFour = BillingCustomer.fullLastFour(cardLast4);
    return LaunchPromotionStatementV2.render(
        LaunchPromotionStatementV2.renewalTemplate(!blank(cardIssuer), lastFour != null),
        Map.ofEntries(
            Map.entry("요금제명", contract.planName()),
            Map.entry("정원", String.valueOf(contract.memberLimit())),
            Map.entry(
                "최초 정상 결제 예정 시각", String.valueOf(toDisplayOffset(contract.freePeriodEndsAt()))),
            Map.entry("직전 이용료", won(previousAmount)),
            Map.entry("정상가", won(contract.monthlyAmountWon())),
            Map.entry("정상가 VAT", won(contract.vatAmountWon())),
            Map.entry("카드사", blank(cardIssuer) ? "" : cardIssuer),
            Map.entry("끝 4자리", lastFour == null ? "" : lastFour),
            Map.entry("해지·환불 고지", CANCELLATION_REFUND_NOTICE),
            Map.entry("약관 버전", termsVersion),
            Map.entry(
                "동의 기한",
                String.format(
                    Locale.KOREA,
                    "%d년 %d월 %d일 %02d:%02d",
                    deadline.getYear(),
                    deadline.getMonthValue(),
                    deadline.getDayOfMonth(),
                    deadline.getHour(),
                    deadline.getMinute())),
            Map.entry("구독 종료 예정일", displayDay(contract.freePeriodEndsAt())),
            Map.entry(
                "결제 기준일",
                String.format(
                    Locale.KOREA,
                    "%d일(그 날짜가 없는 달은 그달 말일)",
                    toDisplay(contract.paidPeriodStartsAt()).getDayOfMonth()))));
  }

  private static String renewalConsentStatementWithTail(
      StoredContract contract,
      String termsVersion,
      String cardIssuer,
      String cardLast4,
      String tail) {
    String lastFour = BillingCustomer.fullLastFour(cardLast4);
    long previousAmount = contract.freeMonths() == 0 ? contract.firstPaymentAmountWon() : 0L;
    return String.format(
        Locale.KOREA,
        "%s %s 정액 요금제(정원 %d명)의 최초 정상 결제 예정 시각은 %s입니다. 직전 이용료 %,d원에서 정상 월 이용료 %,d원"
            + "(부가가치세 %,d원 포함)으로 전환됩니다. 결제 수단은 등록한 카드(%s)입니다. 이 동의만으로 결제하지 않으며,"
            + " 예정 시각부터 한 달 단위로 정상 요금으로 자동 갱신합니다. 전환하기 전에 구독을 해지하면 최초 정상 요금은 청구하지 않습니다."
            + " %s 구독 구매 약관 %s에 동의합니다.",
        BillingQueryRepository.LAUNCH_RENEWAL_STATEMENT_PREFIX,
        contract.planName(),
        contract.memberLimit(),
        toDisplayOffset(contract.freePeriodEndsAt()),
        previousAmount,
        contract.monthlyAmountWon(),
        contract.vatAmountWon(),
        lastFour == null ? cardIssuer : cardIssuer + ", 끝 4자리 " + lastFour,
        tail,
        termsVersion);
  }

  private void requireOwner(StaffPrincipal owner) {
    if (owner == null
        || owner.officeId() == null
        || owner.membershipId() == null
        || !memberships.lockAndCheckOwner(owner.officeId(), owner.membershipId())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    requireActiveOwner(owner);
  }

  private void requireActiveOwner(StaffPrincipal owner) {
    boolean active =
        owner != null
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
    if (!active) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }

  public enum State {
    NOT_AVAILABLE,
    ELIGIBLE,
    CARD_REQUIRED,
    READY_FOR_CONSENT,
    READY_FOR_FIRST_PAYMENT,
    PAYMENT_VERIFYING,
    PAID_PERIOD,
    FREE_PERIOD,
    NORMAL_BILLING
  }

  public enum Reason {
    FEATURE_OFF,
    NOT_SCHEDULED,
    NOT_OPEN_YET,
    APPLICATION_CLOSED,
    CAPACITY_REACHED,
    PAUSED,
    ENDED,
    REGISTRATION_NOT_VERIFIED,
    ALREADY_CLAIMED,
    SPECIAL_TARGET,
    OTHER_BENEFIT,
    SUBSCRIPTION_NOT_ELIGIBLE,
    PLAN_NOT_ELIGIBLE,
    FIRST_PAYMENT_CLOSED,
    WITHDRAWN,
    CLOSED_BY_REFUND
  }

  /** 철회 주체다. 대표 요청이면 소속·사용자, 운영자 결정이면 운영자와 사유를 담는다. */
  private record Withdrawal(
      String reason, Long membershipId, Long userId, Long operatorId, String note) {}

  public record WithdrawRequest(UUID contractId, boolean confirmed) {}

  private record Price(
      boolean valid,
      int revision,
      int memberLimit,
      long monthlyAmountWon,
      int vatRateBp,
      String termsVersion,
      String termsContentHash,
      String termsUrl,
      String planName) {}

  private record PaidConsent(
      long purchaseConsentId,
      Instant recordedAt,
      String termsVersion,
      String statementVersion,
      String statement,
      String statementHash) {}

  record StoredContract(
      UUID contractId,
      long policyRevisionId,
      long membershipId,
      String planCode,
      String planName,
      int priceRevision,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      int discountPercent,
      long firstPaymentAmountWon,
      long firstPaymentVatAmountWon,
      int freeMonths,
      String termsVersion,
      String statementVersion,
      String statement,
      String statementHash,
      Instant confirmedAt,
      Instant paidPeriodStartsAt,
      Instant paidPeriodEndsAt,
      Instant freePeriodEndsAt,
      Instant firstPaymentDeadlineAt,
      Instant withdrawnAt,
      Instant closedAt) {

    boolean closedByRefund() {
      return closedAt != null;
    }

    boolean benefitRecorded() {
      return paidPeriodStartsAt != null;
    }

    boolean withdrawn() {
      return withdrawnAt != null;
    }

    ContractView view() {
      return new ContractView(
          contractId,
          policyRevisionId,
          PlanCode.valueOf(planCode),
          planName,
          priceRevision,
          memberLimit,
          monthlyAmountWon,
          vatAmountWon,
          true,
          discountPercent,
          firstPaymentAmountWon,
          firstPaymentVatAmountWon,
          monthlyAmountWon - firstPaymentAmountWon,
          freeMonths,
          monthlyAmountWon * freeMonths,
          termsVersion,
          statementVersion,
          statement,
          statementHash,
          toDisplayOffset(confirmedAt),
          toDisplayOffset(firstPaymentDeadlineAt),
          toDisplayOffset(withdrawnAt));
    }
  }

  public record ContractRequest(
      PlanCode planCode,
      long policyRevisionId,
      long monthlyAmountWon,
      long firstPaymentAmountWon,
      int discountPercent,
      int freeMonths,
      int memberLimit,
      String termsVersion,
      String termsContentHash,
      String statementHash,
      boolean confirmed,
      @JsonInclude(JsonInclude.Include.NON_NULL) Boolean refundTermsAcknowledged) {}

  public record ConsentRequest(
      UUID contractId,
      String termsVersion,
      long monthlyAmountWon,
      long firstPaymentAmountWon,
      String statementHash,
      boolean confirmed,
      @JsonInclude(JsonInclude.Include.NON_NULL) Boolean refundTermsAcknowledged,
      @JsonInclude(JsonInclude.Include.NON_NULL) OffsetDateTime expectedCardRegisteredAt) {

    public ConsentRequest(
        UUID contractId,
        String termsVersion,
        long monthlyAmountWon,
        long firstPaymentAmountWon,
        String statementHash,
        boolean confirmed,
        Boolean refundTermsAcknowledged) {
      this(
          contractId,
          termsVersion,
          monthlyAmountWon,
          firstPaymentAmountWon,
          statementHash,
          confirmed,
          refundTermsAcknowledged,
          null);
    }
  }

  public record Policy(
      String programCode,
      long policyRevisionId,
      LaunchPaidPromotionPolicyService.Status status,
      OffsetDateTime applicationStartsAt,
      OffsetDateTime applicationEndsAt,
      OffsetDateTime firstPaymentDeadlineAt,
      int discountPercent,
      int freeMonths,
      List<String> eligiblePlanCodes,
      Integer remainingCapacity,
      String publicTitle,
      String publicDescription) {

    static Policy of(Snapshot snapshot) {
      Revision revision = snapshot.revision();
      if (revision == null) {
        return null;
      }
      return new Policy(
          revision.programCode(),
          revision.id(),
          snapshot.status(),
          toDisplayOffset(revision.applicationStartsAt()),
          toDisplayOffset(revision.applicationEndsAt()),
          toDisplayOffset(revision.firstPaymentDeadlineAt()),
          revision.discountPercent(),
          revision.freeMonths(),
          revision.eligiblePlanCodes(),
          snapshot.remainingCapacity(),
          revision.publicTitle(),
          revision.publicDescription());
    }

    /** 계약이 확정한 개정 조건과 계약의 실제 첫 결제 기한(계약 스냅샷과 지금 개정 중 늦은 쪽)을 보여 준다. */
    static Policy contracted(Revision contracted, Snapshot now, Instant deadline) {
      return new Policy(
          contracted.programCode(),
          contracted.id(),
          now.status(),
          toDisplayOffset(contracted.applicationStartsAt()),
          toDisplayOffset(contracted.applicationEndsAt()),
          toDisplayOffset(deadline),
          contracted.discountPercent(),
          contracted.freeMonths(),
          contracted.eligiblePlanCodes(),
          now.remainingCapacity(),
          contracted.publicTitle(),
          contracted.publicDescription());
    }
  }

  public record Offer(
      long policyRevisionId,
      PlanCode planCode,
      String planName,
      int priceRevision,
      int memberLimit,
      long occupiedSeats,
      long monthlyAmountWon,
      long vatAmountWon,
      boolean vatIncluded,
      int discountPercent,
      long firstPaymentAmountWon,
      long firstPaymentVatAmountWon,
      long discountAmountWon,
      int freeMonths,
      long freeBenefitAmountWon,
      String termsVersion,
      String termsContentHash,
      String termsUrl,
      String statementVersion,
      String statement,
      String statementHash,
      @JsonInclude(JsonInclude.Include.NON_NULL) List<CheckItem> checkItems) {
    @Schema(
        description =
            "월 이용료(정상가)의 공급가액·부가세·합계 분해. totalAmount는 monthlyAmountWon, vatAmount는 vatAmountWon과"
                + " 같다")
    @JsonProperty(value = "amountBreakdown", access = JsonProperty.Access.READ_ONLY)
    public AmountBreakdown amountBreakdown() {
      return AmountBreakdown.ofStoredVat(monthlyAmountWon, vatAmountWon);
    }

    @Schema(
        description =
            "첫 결제 금액의 공급가액·부가세·합계 분해. totalAmount가 실제 첫 결제액이며 firstPaymentAmountWon, vatAmount는"
                + " firstPaymentVatAmountWon과 같다")
    @JsonProperty(value = "firstPaymentBreakdown", access = JsonProperty.Access.READ_ONLY)
    public AmountBreakdown firstPaymentBreakdown() {
      return AmountBreakdown.ofStoredVat(firstPaymentAmountWon, firstPaymentVatAmountWon);
    }
  }

  public record ContractView(
      UUID contractId,
      long policyRevisionId,
      PlanCode planCode,
      String planName,
      int priceRevision,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      boolean vatIncluded,
      int discountPercent,
      long firstPaymentAmountWon,
      long firstPaymentVatAmountWon,
      long discountAmountWon,
      int freeMonths,
      long freeBenefitAmountWon,
      String termsVersion,
      String statementVersion,
      String statement,
      String statementHash,
      OffsetDateTime confirmedAt,
      OffsetDateTime firstPaymentDeadlineAt,
      OffsetDateTime withdrawnAt) {
    @Schema(
        description =
            "월 이용료(정상가)의 공급가액·부가세·합계 분해. totalAmount는 monthlyAmountWon, vatAmount는 vatAmountWon과"
                + " 같다")
    @JsonProperty(value = "amountBreakdown", access = JsonProperty.Access.READ_ONLY)
    public AmountBreakdown amountBreakdown() {
      return AmountBreakdown.ofStoredVat(monthlyAmountWon, vatAmountWon);
    }

    @Schema(
        description =
            "첫 결제 금액의 공급가액·부가세·합계 분해. totalAmount가 실제 첫 결제액이며 firstPaymentAmountWon, vatAmount는"
                + " firstPaymentVatAmountWon과 같다")
    @JsonProperty(value = "firstPaymentBreakdown", access = JsonProperty.Access.READ_ONLY)
    public AmountBreakdown firstPaymentBreakdown() {
      return AmountBreakdown.ofStoredVat(firstPaymentAmountWon, firstPaymentVatAmountWon);
    }
  }

  public record CheckItem(String code, String text) {}

  public record ConsentView(
      String termsVersion,
      String statementVersion,
      String statement,
      String statementHash,
      boolean consented,
      OffsetDateTime consentedAt,
      @JsonInclude(JsonInclude.Include.NON_NULL) List<CheckItem> checkItems,
      @JsonInclude(JsonInclude.Include.NON_NULL) OffsetDateTime cardRegisteredAt) {}

  /**
   * 혜택 일정이다. {@code confirmed}가 거짓이면 지금 첫 결제를 승인한다고 가정한 미리보기이고, 참이면 첫 결제 성공 때 기록된 일정이다. 정상 요금 첫 청구는
   * {@code freePeriodEndsAt}에 시작한다.
   */
  public record ScheduleView(
      boolean confirmed,
      OffsetDateTime paidPeriodStartsAt,
      OffsetDateTime paidPeriodEndsAt,
      OffsetDateTime freePeriodEndsAt,
      OffsetDateTime normalBillingStartsAt,
      OffsetDateTime renewalConsentOpensAt,
      OffsetDateTime renewalConsentExpiresAt,
      boolean renewalConsentRecorded) {

    static ScheduleView preview(LaunchPaidPromotionSchedule.Schedule schedule) {
      return new ScheduleView(
          false,
          toDisplayOffset(schedule.paidPeriodStartsAt()),
          toDisplayOffset(schedule.paidPeriodEndsAt()),
          toDisplayOffset(schedule.freePeriodEndsAt()),
          toDisplayOffset(schedule.freePeriodEndsAt()),
          null,
          null,
          false);
    }

    static ScheduleView confirmed(StoredContract contract, boolean renewalConsentRecorded) {
      return new ScheduleView(
          true,
          toDisplayOffset(contract.paidPeriodStartsAt()),
          toDisplayOffset(contract.paidPeriodEndsAt()),
          toDisplayOffset(contract.freePeriodEndsAt()),
          toDisplayOffset(contract.freePeriodEndsAt()),
          toDisplayOffset(LaunchPaidPromotionService.renewalConsentOpensAt(contract)),
          toDisplayOffset(contract.freePeriodEndsAt()),
          renewalConsentRecorded);
    }
  }

  public record PromotionStatus(
      boolean enabled,
      State state,
      String unavailableReason,
      Policy policy,
      Offer offer,
      String offerUnavailableReason,
      ContractView contract,
      ConsentView consent,
      ScheduleView schedule,
      boolean cardReady,
      boolean reconsentRequired,
      boolean firstPaymentRequiresExplicitAction) {

    static PromotionStatus unavailable(boolean enabled, Reason reason, Policy policy) {
      return new PromotionStatus(
          enabled,
          State.NOT_AVAILABLE,
          reason.name(),
          policy,
          null,
          null,
          null,
          null,
          null,
          false,
          false,
          true);
    }
  }
}
