package com.sairo.be.domain.billing.service;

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
import com.sairo.be.domain.billing.repository.BillingQueryRepository.FlatRateTerms;
import com.sairo.be.domain.billing.repository.SubscriptionPurchaseConsentRepository;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.GeneralFlatRateEvidence.Acknowledgement;
import com.sairo.be.domain.billing.service.GeneralFlatRateEvidence.CheckItem;
import com.sairo.be.domain.billing.service.GeneralFlatRateEvidence.Statement;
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
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@Service
public class FlatRatePaidConversionService {

  public static final String STATEMENT_VERSION = "FLAT_RATE_PAID_CONVERSION_V1";
  public static final String RECONSENT_STATEMENT_VERSION = "FLAT_RATE_PAID_RECONSENT_V1";
  private static final String OPERATION = "POST /api/subscriptions/flat-rate-paid-conversion";

  private final JdbcClient jdbc;
  private final Clock clock;
  private final AdvisoryLock locks;
  private final OfficeClosureMembershipService memberships;
  private final TermsCatalogService terms;
  private final TermsAgreementRepository termsAgreements;
  private final SubscriptionPurchaseConsentRepository consents;
  private final BillingCustomerRepository customers;
  private final BillingQueryRepository queries;
  private final BillingContextService context;
  private final ResubscriptionAccess resubscriptions;
  private final PaymentGatewayRouter router;
  private final IdempotentRequests idempotency;
  private final ObjectMapper mapper;
  private final GeneralFlatRateEvidence generalEvidence;
  private final boolean enabled;
  private final boolean requireLiveCard;

  public FlatRatePaidConversionService(
      JdbcClient jdbc,
      Clock clock,
      AdvisoryLock locks,
      OfficeClosureMembershipService memberships,
      TermsCatalogService terms,
      TermsAgreementRepository termsAgreements,
      SubscriptionPurchaseConsentRepository consents,
      BillingCustomerRepository customers,
      BillingQueryRepository queries,
      BillingContextService context,
      ResubscriptionAccess resubscriptions,
      PaymentGatewayRouter router,
      IdempotentRequests idempotency,
      ObjectMapper mapper,
      GeneralFlatRateEvidence generalEvidence,
      @Value("${sairo.billing.flat-rate-paid-conversion-enabled:false}") boolean enabled,
      @Value("#{environment.acceptsProfiles(T(org.springframework.core.env.Profiles).of('prod'))}")
          boolean requireLiveCard) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.locks = locks;
    this.memberships = memberships;
    this.terms = terms;
    this.termsAgreements = termsAgreements;
    this.consents = consents;
    this.customers = customers;
    this.queries = queries;
    this.context = context;
    this.resubscriptions = resubscriptions;
    this.router = router;
    this.idempotency = idempotency;
    this.mapper = mapper;
    this.generalEvidence = generalEvidence;
    this.enabled = enabled;
    this.requireLiveCard = requireLiveCard;
  }

  @Transactional(readOnly = true)
  public Conversion status(StaffPrincipal owner) {
    requireActiveOwner(owner);
    Instant now = now();
    Optional<FlatRateTerms> found = queries.findFlatRateTerms(owner.officeId());
    if (found.isEmpty() || !viewable(found.get(), owner.officeId())) {
      return Conversion.unavailable(
          enabled,
          found.filter(terms -> GENERAL_KIND.equals(terms.kind())).isPresent()
              ? GeneralFirstPaidAccess.Reason.OFFICE_NOT_OPENED.name()
              : null);
    }
    FlatRateTerms contract = found.get();
    Subscription subscription = context.requireSubscription(owner.officeId());
    Instant chargeNotBefore = chargeNotBefore(owner.officeId());
    Optional<PaidConsent> consent = latestConsent(contract.contractId());
    Optional<BillingCustomer> customer =
        customers.findByOfficeId(owner.officeId()).filter(context::cardUsable);
    boolean general = GENERAL_KIND.equals(contract.kind());
    boolean cardReady =
        customer
            .filter(this::chargeable)
            .filter(value -> !general || value.getBillingKeyRegisteredAt() != null)
            .isPresent();
    String planName = planName(contract.planCode());
    boolean paidStatus = paidStatus(subscription);
    String termsVersion =
        terms
            .findInForceByCode(PurchaseConsentService.PURCHASE_TERMS_CODE)
            .map(TermsVersionView::version)
            .orElse(contract.termsVersion());
    Statement generalStatement =
        general && cardReady
            ? generalPaymentStatement(
                owner.officeId(),
                contract,
                subscription,
                termsVersion,
                customer.orElseThrow(),
                paidStatus,
                now)
            : null;
    String termsContentHash = general ? generalEvidence.termsHash(termsVersion) : null;
    String statement =
        general
            ? (generalStatement == null ? null : generalStatement.text())
            : statement(planName, contract, termsVersion, paidStatus);
    State state;
    String unavailableReason = null;
    if (subscription.getStatus() == SubscriptionStatus.TRIAL
        || chargeNotBefore == null
        || now.isBefore(chargeNotBefore)) {
      state = State.FREE_PERIOD;
    } else if (!paidStatus && !startable(subscription, now)) {
      state = State.NOT_AVAILABLE;
    } else if (GENERAL_KIND.equals(contract.kind()) && !generalOpen(owner.officeId())) {
      state = State.NOT_AVAILABLE;
      unavailableReason = ELIGIBILITY_UNDER_REVIEW;
    } else if ((!general || paidStatus || cardReady)
        && consent.filter(c -> current(subscription, c, chargeNotBefore, general)).isPresent()) {
      state = paidStatus ? State.PAID : State.CONSENTED;
    } else if (!routeOpen(contract, owner.officeId())) {
      state = State.NOT_AVAILABLE;
      unavailableReason = GeneralFirstPaidAccess.Reason.OFFICE_NOT_OPENED.name();
    } else if (!cardReady) {
      state = State.CARD_REQUIRED;
    } else if (general && generalStatement == null) {
      state = State.NOT_AVAILABLE;
    } else {
      state = State.READY_FOR_CONSENT;
    }
    if (general && state == State.CONSENTED) {
      Optional<GeneralFlatRateEvidence.Agreed> agreed =
          consent.flatMap(c -> generalEvidence.agreed(c.purchaseConsentId()));
      if (agreed.isPresent()) {
        generalStatement = agreed.get().statement();
        statement = generalStatement.text();
        termsVersion = agreed.get().termsVersion();
        termsContentHash = agreed.get().termsHash();
      }
    }
    return new Conversion(
        true,
        state,
        contract.contractId(),
        PlanCode.valueOf(contract.planCode()),
        planName,
        contract.priceRevision(),
        contract.memberLimit(),
        contract.monthlyAmountWon(),
        contract.vatAmountWon(),
        true,
        termsVersion,
        toDisplayOffset(chargeNotBefore),
        cardReady,
        statement,
        statement == null ? null : FlatRateContractService.sha256(statement),
        general
            ? (paidStatus ? GeneralFlatRateEvidence.RECONSENT : GeneralFlatRateEvidence.CONVERSION)
            : statementVersion(paidStatus),
        consent.map(PaidConsent::recordedAt).map(r -> toDisplayOffset(r)).orElse(null),
        state == State.CONSENTED,
        true,
        contract.kind(),
        unavailableReason,
        termsContentHash,
        generalStatement == null ? List.of() : generalStatement.checkItems(),
        generalStatement == null
            ? null
            : toDisplayOffset(customer.orElseThrow().getBillingKeyRegisteredAt()));
  }

  private boolean routeOpen(FlatRateTerms contract, long officeId) {
    if (LAUNCH_KIND.equals(contract.kind())) {
      return enabled;
    }
    return GENERAL_KIND.equals(contract.kind())
        && ((enabled && context.generalFirstPaidOpenFor(officeId))
            || context.generalFirstPaidOfficeOpen(officeId));
  }

  private boolean viewable(FlatRateTerms contract, long officeId) {
    return routeOpen(contract, officeId)
        || (GENERAL_KIND.equals(contract.kind())
            && paidStatus(context.requireSubscription(officeId)));
  }

  private boolean conversionOpenFor(StaffPrincipal owner) {
    return owner != null
        && owner.officeId() != null
        && queries
            .findFlatRateTerms(owner.officeId())
            .filter(contract -> routeOpen(contract, owner.officeId()))
            .isPresent();
  }

  private boolean generalOpen(long officeId) {
    return jdbc.sql("SELECT billing_general_first_paid_open(:office)")
        .param("office", officeId)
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

  @Transactional
  public Conversion consent(StaffPrincipal owner, ConsentRequest request, String idempotencyKey) {
    if (!enabled && !conversionOpenFor(owner)) {
      throw GeneralFirstPaidAccess.notOpen(context, owner == null ? null : owner.officeId());
    }
    requireOwner(owner);
    if (request == null || request.contractId() == null || !request.confirmed()) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    return idempotency.execute(
        owner,
        OPERATION,
        idempotencyKey,
        mapper.valueToTree(request),
        Conversion.class,
        200,
        () -> consentOnce(owner, request));
  }

  private Conversion consentOnce(StaffPrincipal owner, ConsentRequest request) {
    long officeId = owner.officeId();
    locks.lockForTransaction("billing:office-subscription:" + officeId);
    FlatRateTerms contract =
        queries
            .findFlatRateTerms(officeId)
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    boolean general = GENERAL_KIND.equals(contract.kind());
    Subscription subscription = context.requireSubscription(officeId);
    locks.lockForTransaction("billing:subscription:" + subscription.getId());
    if (general) {
      context.lockOpeningForTransaction(officeId);
    }
    locks.lockForTransaction(BillingKeyService.lockKey(officeId));
    if (!routeOpen(contract, officeId)) {
      throw general
          ? GeneralFirstPaidAccess.notOpen(context, officeId)
          : new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (!contract.contractId().equals(request.contractId())) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    Optional<PaidConsent> existing = latestConsent(contract.contractId());
    if (existing.isPresent()
        && !general
        && current(subscription, existing.get(), chargeNotBefore(officeId), false)
        && existing.get().termsVersion().equals(request.termsVersion())) {
      return status(owner);
    }
    context.requireOfficeNotRevoked(officeId);
    VerifiedEmailRequirement.require(jdbc, owner.userId());
    Instant now = now();
    Instant chargeNotBefore = chargeNotBefore(officeId);
    if ((!paidStatus(subscription) && !startable(subscription, now))
        || chargeNotBefore == null
        || now.isBefore(chargeNotBefore)
        || (GENERAL_KIND.equals(contract.kind()) && !generalOpen(officeId))) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    TermsVersionView inForce =
        terms
            .findInForceByCode(PurchaseConsentService.PURCHASE_TERMS_CODE)
            .orElseThrow(() -> new BusinessException(ErrorCode.FEATURE_NOT_OPEN));
    if (general
        && existing
            .filter(c -> current(subscription, c, chargeNotBefore, true))
            .flatMap(c -> generalEvidence.agreed(c.purchaseConsentId()))
            .filter(agreed -> repeats(agreed, contract, officeId, request))
            .isPresent()) {
      return status(owner);
    }
    if (!inForce.version().equals(request.termsVersion())
        || !termsCoverContract(inForce.version(), contract.termsVersion())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    boolean reconsent = paidStatus(subscription);
    BillingCustomer customer =
        customers
            .findByOfficeId(officeId)
            .filter(context::cardUsable)
            .orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED));
    if (!chargeable(customer)) {
      throw new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED);
    }
    Statement generalStatement =
        general
            ? generalPaymentStatement(
                officeId, contract, subscription, inForce.version(), customer, reconsent, now)
            : null;
    String statementVersion = statementVersion(reconsent);
    String statement;
    if (general) {
      if (generalStatement == null
          || request.expectedCardRegisteredAt() == null
          || !request
              .expectedCardRegisteredAt()
              .toInstant()
              .equals(customer.getBillingKeyRegisteredAt())
          || !generalEvidence.termsHash(inForce.version()).equals(request.termsContentHash())) {
        throw new BusinessException(ErrorCode.CONSENT_TERMS_MISMATCH);
      }
      GeneralFlatRateEvidence.requireChecks(
          generalStatement.checkItems(), request.acknowledgedCheckItems());
      statementVersion = generalStatement.version();
      statement = generalStatement.text();
    } else {
      statement = statement(planName(contract.planCode()), contract, inForce.version(), reconsent);
    }
    if (request.monthlyAmountWon() != contract.monthlyAmountWon()
        || request.vatAmountWon() != contract.vatAmountWon()
        || request.memberLimit() != contract.memberLimit()
        || !FlatRateContractService.sha256(statement).equals(request.statementHash())) {
      throw new BusinessException(ErrorCode.CONSENT_TERMS_MISMATCH);
    }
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
                legacyPlan(contract.planCode()),
                members,
                contract.monthlyAmountWon(),
                contract.vatAmountWon(),
                contract.monthlyAmountWon(),
                now,
                periodEnd,
                periodEnd,
                true,
                now));
    UUID paidConsentId = UUID.randomUUID();
    jdbc.sql(
            """
            INSERT INTO billing_flat_rate_paid_consent (id, contract_id, office_id, subscription_id,
                consented_by_membership_id, consented_by_user_id, terms_agreement_id,
                purchase_consent_id, billing_key_environment, statement_version, statement_text,
                statement_hash, charge_not_before, recorded_at)
            VALUES (:id, :contract, :office, :subscription, :membership, :user, :agreement,
                :legacy, :environment, :version, :statement, :hash, :notBefore, :now)
            """)
        .param("id", paidConsentId)
        .param("contract", contract.contractId())
        .param("office", officeId)
        .param("subscription", subscription.getId())
        .param("membership", owner.membershipId())
        .param("user", owner.userId())
        .param("agreement", agreement.getId())
        .param("legacy", legacy.getId())
        .param("environment", customer.billingKeyProvenance().environment().name())
        .param("version", statementVersion)
        .param("statement", statement)
        .param("hash", FlatRateContractService.sha256(statement))
        .param("notBefore", Timestamp.from(chargeNotBefore))
        .param("now", Timestamp.from(now))
        .update();
    if (generalStatement != null) {
      generalEvidence.record(
          owner,
          contract.contractId(),
          paidConsentId,
          subscription.getId(),
          inForce.version(),
          contract.monthlyAmountWon(),
          now,
          customer.getBillingKeyRegisteredAt(),
          generalStatement);
    }
    subscription.markEventRecorded(now);
    return status(owner);
  }

  private boolean startable(Subscription subscription, Instant now) {
    return subscription.getStatus() == SubscriptionStatus.PRE_PAYMENT
        || resubscriptions.payable(subscription.getOfficeId(), now);
  }

  private static boolean paidStatus(Subscription subscription) {
    return paidStatus(subscription.getStatus());
  }

  static boolean paidStatus(SubscriptionStatus status) {
    return status == SubscriptionStatus.ACTIVE
        || status == SubscriptionStatus.PAST_DUE_GRACE
        || status == SubscriptionStatus.PAST_DUE_RESTRICTED;
  }

  private Statement generalPaymentStatement(
      long officeId,
      FlatRateTerms contract,
      Subscription subscription,
      String termsVersion,
      BillingCustomer customer,
      boolean reconsent,
      Instant now) {
    if (reconsent && queries.renewalStoppedByLateFirstPayment(subscription.getId())) {
      return null;
    }
    Instant scheduled = subscription.getCurrentPeriodEnd();
    if (reconsent && (scheduled == null || !now.isBefore(scheduled))) {
      if (subscription.getStatus() == SubscriptionStatus.ACTIVE) {
        return null;
      }
      scheduled = null;
    }
    return generalEvidence.payment(
        officeId,
        planName(contract.planCode()),
        contract.memberLimit(),
        contract.monthlyAmountWon(),
        contract.vatAmountWon(),
        termsVersion,
        reconsent,
        scheduled,
        customer.trustedLastFour());
  }

  private boolean chargeable(BillingCustomer customer) {
    PgProvenance provenance = customer.billingKeyProvenance();
    return cardAccepted(provenance, requireLiveCard)
        && router.forRecorded(provenance, PgAccess.CHARGE).isUsable();
  }

  static boolean cardAccepted(PgProvenance provenance, boolean requireLiveCard) {
    return provenance.isKnown() && (provenance.isLive() || !requireLiveCard);
  }

  private Instant chargeNotBefore(long officeId) {
    return jdbc.sql("SELECT billing_flat_rate_contract_charge_not_before(:office)")
        .param("office", officeId)
        .query(Timestamp.class)
        .optional()
        .map(Timestamp::toInstant)
        .orElse(null);
  }

  private boolean repeats(
      GeneralFlatRateEvidence.Agreed agreed,
      FlatRateTerms contract,
      long officeId,
      ConsentRequest request) {
    return agreed.termsVersion().equals(request.termsVersion())
        && agreed.termsHash().equals(request.termsContentHash())
        && agreed.statement().hash().equals(request.statementHash())
        && agreed.statement().checkItems().stream()
            .map(item -> new Acknowledgement(item.code(), item.sha256()))
            .toList()
            .equals(request.acknowledgedCheckItems())
        && request.monthlyAmountWon() == contract.monthlyAmountWon()
        && request.vatAmountWon() == contract.vatAmountWon()
        && request.memberLimit() == contract.memberLimit()
        && request.expectedCardRegisteredAt() != null
        && customers
            .findByOfficeId(officeId)
            .filter(context::cardUsable)
            .filter(this::chargeable)
            .map(BillingCustomer::getBillingKeyRegisteredAt)
            .filter(request.expectedCardRegisteredAt().toInstant()::equals)
            .isPresent();
  }

  private boolean current(
      Subscription subscription, PaidConsent paid, Instant chargeNotBefore, boolean general) {
    return chargeNotBefore != null
        && !paid.recordedAt().isBefore(chargeNotBefore)
        && terms.isAgreementCurrent(PurchaseConsentService.PURCHASE_TERMS_CODE, paid.termsVersion())
        && (!general || queries.flatRatePaidConsentChargeable(paid.purchaseConsentId()))
        && consents
            .findFirstBySubscriptionIdOrderByIdDesc(subscription.getId())
            .filter(SubscriptionPurchaseConsent::isAgreed)
            .map(c -> c.getId().equals(paid.purchaseConsentId()))
            .orElse(false);
  }

  private Optional<PaidConsent> latestConsent(UUID contractId) {
    return jdbc.sql(
            """
            SELECT pc.purchase_consent_id, pc.recorded_at, ta.terms_version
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
                    rs.getString("terms_version")))
        .optional();
  }

  private String planName(String planCode) {
    return jdbc.sql("SELECT display_name FROM billing_seat_plan WHERE code = :code")
        .param("code", planCode)
        .query(String.class)
        .single();
  }

  private static SubscriptionPlan legacyPlan(String planCode) {
    return PlanCode.PERSONAL.name().equals(planCode)
        ? SubscriptionPlan.SOLO
        : SubscriptionPlan.TEAM;
  }

  static String statementVersion(boolean reconsent) {
    return reconsent ? RECONSENT_STATEMENT_VERSION : STATEMENT_VERSION;
  }

  static String statement(
      String planName, FlatRateTerms contract, String termsVersion, boolean reconsent) {
    if (reconsent) {
      return String.format(
          Locale.KOREA,
          "%s 정액 요금제(업무 이용 정원 %d명)를 이미 이용 중인 사무소입니다. 대표 변경 등으로 철회된 구독 구매 동의를 다시 받습니다. 요금과 정원은 그대로이며"
              + " 월 이용료는 %,d원(부가가치세 %,d원 포함)입니다. 이 동의만으로 결제가 실행되지는 않지만, 미납액이 있으면 이 동의 후에는 등록된 카드로"
              + " 다시 청구될 수 있으며, 이후에도 등록한 카드로 한 달 단위 자동 갱신 결제가 같은 금액으로 이어집니다. 해지는 구독 화면에서 언제든 예약할 수"
              + " 있습니다. 구독 구매 약관 %s에 동의합니다.",
          planName,
          contract.memberLimit(),
          contract.monthlyAmountWon(),
          contract.vatAmountWon(),
          termsVersion);
    }
    return String.format(
        Locale.KOREA,
        "%s 정액 요금제(업무 이용 정원 %d명)로 유료 이용을 직접 선택해 시작합니다. 월 이용료는 %,d원(부가가치세 %,d원 포함)이며,"
            + " 등록한 카드로 첫 결제를 승인하면 그때부터 한 달 단위로 자동 갱신되어 매월 같은 금액이 청구됩니다. 첫 결제가 성공하기"
            + " 전에는 유료 이용이 시작되지 않고 어떤 금액도 청구되지 않습니다. 해지는 구독 화면에서 언제든 예약할 수 있습니다."
            + " 구독 구매 약관 %s에 동의합니다.",
        planName,
        contract.memberLimit(),
        contract.monthlyAmountWon(),
        contract.vatAmountWon(),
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

  private static final String LAUNCH_KIND = "LAUNCH_TRIAL_CONTINUATION";
  private static final String GENERAL_KIND = "GENERAL_FIRST_PAID";
  static final String ELIGIBILITY_UNDER_REVIEW = "ELIGIBILITY_UNDER_REVIEW";

  public enum State {
    NOT_AVAILABLE,
    FREE_PERIOD,
    CARD_REQUIRED,
    READY_FOR_CONSENT,
    CONSENTED,
    PAID
  }

  private record PaidConsent(long purchaseConsentId, Instant recordedAt, String termsVersion) {}

  public record ConsentRequest(
      UUID contractId,
      String termsVersion,
      long monthlyAmountWon,
      long vatAmountWon,
      int memberLimit,
      String statementHash,
      boolean confirmed,
      @JsonInclude(JsonInclude.Include.NON_NULL) String termsContentHash,
      @JsonInclude(JsonInclude.Include.NON_NULL) List<Acknowledgement> acknowledgedCheckItems,
      @JsonInclude(JsonInclude.Include.NON_NULL) OffsetDateTime expectedCardRegisteredAt) {
    public ConsentRequest(
        UUID contractId,
        String termsVersion,
        long monthlyAmountWon,
        long vatAmountWon,
        int memberLimit,
        String statementHash,
        boolean confirmed) {
      this(
          contractId,
          termsVersion,
          monthlyAmountWon,
          vatAmountWon,
          memberLimit,
          statementHash,
          confirmed,
          null,
          null,
          null);
    }
  }

  public record Conversion(
      boolean enabled,
      State state,
      UUID contractId,
      PlanCode planCode,
      String planName,
      Integer priceRevision,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      boolean vatIncluded,
      String termsVersion,
      OffsetDateTime chargeNotBefore,
      boolean cardReady,
      String statement,
      String statementHash,
      String statementVersion,
      OffsetDateTime consentedAt,
      boolean firstPaymentAvailable,
      boolean firstPaymentRequiresExplicitAction,
      String contractKind,
      String unavailableReason,
      @JsonInclude(JsonInclude.Include.NON_NULL) String termsContentHash,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) List<CheckItem> checkItems,
      @JsonInclude(JsonInclude.Include.NON_NULL) OffsetDateTime cardRegisteredAt) {
    @Schema(
        description =
            "월 이용료의 공급가액·부가세·합계 분해. totalAmount는 monthlyAmountWon, vatAmount는 vatAmountWon과 같다")
    @JsonProperty(value = "amountBreakdown", access = JsonProperty.Access.READ_ONLY)
    public AmountBreakdown amountBreakdown() {
      return AmountBreakdown.ofStoredVat(monthlyAmountWon, vatAmountWon);
    }

    static Conversion unavailable(boolean enabled, String unavailableReason) {
      return new Conversion(
          enabled,
          State.NOT_AVAILABLE,
          null,
          null,
          null,
          null,
          0,
          0,
          0,
          true,
          null,
          null,
          false,
          null,
          null,
          STATEMENT_VERSION,
          null,
          false,
          true,
          null,
          unavailableReason,
          null,
          List.of(),
          null);
    }
  }
}
