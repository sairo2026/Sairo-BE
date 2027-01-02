package com.sairo.be.domain.billing.service;

import static com.sairo.be.global.support.TimeRules.displayDate;
import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.GeneralFlatRateEvidence.Acknowledgement;
import com.sairo.be.domain.billing.service.GeneralFlatRateEvidence.CheckItem;
import com.sairo.be.domain.billing.service.GeneralFlatRateEvidence.Statement;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.office.service.OfficeClosureMembershipService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.IdempotentRequests;
import io.swagger.v3.oas.annotations.media.Schema;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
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
public class FlatRateContractService {

  public static final String STATEMENT_VERSION = "FLAT_RATE_CONTRACT_V1";
  public static final String CURRENT_TERMS_STATEMENT_VERSION = "FLAT_RATE_CONTRACT_V2";
  private static final String OPERATION = "POST /api/subscriptions/flat-rate-contract";

  private final JdbcClient jdbc;
  private final Clock clock;
  private final AdvisoryLock locks;
  private final OfficeClosureMembershipService memberships;
  private final TermsCatalogService terms;
  private final IdempotentRequests idempotency;
  private final ObjectMapper mapper;
  private final BillingNoticeDispatcher noticeDispatcher;
  private final GeneralFlatRateEvidence generalEvidence;
  private final boolean enabled;
  private final BillingContextService context;
  private final GeneralFirstPaidAccess access;
  private final ResubscriptionAccess resubscriptions;

  public FlatRateContractService(
      JdbcClient jdbc,
      Clock clock,
      AdvisoryLock locks,
      OfficeClosureMembershipService memberships,
      TermsCatalogService terms,
      IdempotentRequests idempotency,
      ObjectMapper mapper,
      BillingNoticeDispatcher noticeDispatcher,
      GeneralFlatRateEvidence generalEvidence,
      BillingContextService context,
      GeneralFirstPaidAccess access,
      ResubscriptionAccess resubscriptions,
      @Value("${sairo.billing.flat-rate-contract-confirmation-enabled:false}") boolean enabled) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.locks = locks;
    this.memberships = memberships;
    this.terms = terms;
    this.idempotency = idempotency;
    this.mapper = mapper;
    this.noticeDispatcher = noticeDispatcher;
    this.generalEvidence = generalEvidence;
    this.context = context;
    this.access = access;
    this.resubscriptions = resubscriptions;
    this.enabled = enabled;
  }

  @Transactional(readOnly = true)
  public ContractStatus status(StaffPrincipal owner, UUID quoteId) {
    if (!hasActiveOwner(owner)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    Instant now = now();
    boolean open = access.contractOpenFor(owner.officeId(), enabled);
    Optional<Contract> existing =
        resubscriptions.contractableSince(owner.officeId(), now).isPresent()
            ? Optional.empty()
            : stored(owner.officeId()).map(Stored::contract);
    if (existing.isPresent()) {
      boolean general = existing.get().kind() == Kind.GENERAL_FIRST_PAID;
      return new ContractStatus(
          open, existing.get(), null, false, false, access.overview(owner, general, false, now));
    }
    Offer offer = open ? offerOrNull(owner, quoteId, now) : null;
    return new ContractStatus(
        open,
        null,
        offer,
        false,
        enabled && offer == null && newQuoteRequired(owner.officeId(), now),
        access.overview(owner, false, offer != null, now));
  }

  private Offer offerOrNull(StaffPrincipal owner, UUID quoteId, Instant now) {
    try {
      return requireDraft(owner, quoteId, now).offer();
    } catch (BusinessException e) {
      return null;
    }
  }

  private boolean newQuoteRequired(long officeId, Instant now) {
    Optional<String> inForce =
        terms
            .findInForceByCode(PurchaseConsentService.PURCHASE_TERMS_CODE)
            .map(view -> view.version());
    return inForce.isPresent()
        && trialBinding(officeId, now, inForce.get())
            .filter(binding -> binding.inFreePeriod() || binding.afterFreePeriod())
            .filter(binding -> !binding.quoteCurrent())
            .isPresent();
  }

  @Transactional
  public Contract confirm(StaffPrincipal owner, ConfirmRequest request, String idempotencyKey) {
    if (!enabled
        && (owner == null
            || owner.officeId() == null
            || !access.contractOpenFor(owner.officeId(), false))) {
      throw GeneralFirstPaidAccess.notOpen(context, owner == null ? null : owner.officeId());
    }
    requireOwner(owner);
    if (request == null || request.quoteId() == null || !request.confirmed()) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    return idempotency.execute(
        owner,
        OPERATION,
        idempotencyKey,
        mapper.valueToTree(request),
        Contract.class,
        200,
        () -> confirmOnce(owner, request));
  }

  private Contract confirmOnce(StaffPrincipal owner, ConfirmRequest request) {
    long officeId = owner.officeId();
    locks.lockForTransaction("billing:office-subscription:" + officeId);
    long subscriptionId =
        jdbc.sql("SELECT id FROM subscription WHERE office_id = :office")
            .param("office", officeId)
            .query(Long.class)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    locks.lockForTransaction("billing:subscription:" + subscriptionId);
    jdbc.sql("SELECT billing_lock_office_seats(:office)")
        .param("office", officeId)
        .query(Long.class)
        .single();
    jdbc.sql("SELECT id FROM office_registration WHERE resulting_office_id = :office FOR KEY SHARE")
        .param("office", officeId)
        .query(Long.class)
        .list();
    context.lockOpeningForTransaction(officeId);
    if (!access.contractOpenFor(officeId, enabled)) {
      throw GeneralFirstPaidAccess.notOpen(context, officeId);
    }

    Instant now = now();
    boolean resubscribing = resubscriptions.contractableSince(officeId, now).isPresent();
    Optional<Stored> existing = resubscribing ? Optional.empty() : stored(officeId);
    if (existing.isPresent()) {
      Stored record = existing.get();
      if (record.membershipId() != owner.membershipId()) {
        throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
      }
      if (!record.contract().quoteId().equals(request.quoteId())) {
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      }
      return record.contract();
    }

    context.requireOfficeNotRevoked(officeId);
    VerifiedEmailRequirement.require(jdbc, owner.userId());
    Draft draft = requireDraft(owner, request.quoteId(), now);
    Offer offer = draft.offer();
    if (!offer.quoteId().equals(request.quoteId())) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    if (request.monthlyAmountWon() != offer.monthlyAmountWon()
        || request.vatAmountWon() != offer.vatAmountWon()
        || request.memberLimit() != offer.memberLimit()
        || !offer.termsVersion().equals(request.termsVersion())
        || !offer.termsContentHash().equals(request.termsContentHash())
        || !offer.statementHash().equals(request.statementHash())
        || !Objects.equals(
            toInstant(request.firstChargeEligibleAt()), toInstant(offer.firstChargeEligibleAt()))) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    if (!offer.checkItems().isEmpty()) {
      GeneralFlatRateEvidence.requireChecks(offer.checkItems(), request.acknowledgedCheckItems());
    }
    if (offer.kind() == Kind.GENERAL_FIRST_PAID) {
      access.recordCandidate(officeId);
    }
    int round = resubscribing ? resubscriptions.closeEarlierContracts(owner, subscriptionId) : 1;
    UUID contractId = UUID.randomUUID();
    jdbc.sql(
            """
            INSERT INTO billing_flat_rate_contract (id, office_id, kind, quote_id,
                confirmed_by_membership_id, confirmed_by_user_id, seat_revision, plan_code,
                price_revision, member_limit, occupied_seats, monthly_amount_won, vat_amount_won,
                vat_rate_bp, terms_code, terms_version, terms_content_hash, statement_version,
                statement_text, statement_hash, first_charge_eligible_at, confirmed_at, status,
                contract_round)
            SELECT :id, :office, :kind, q.id, :membership, :user, CAST(:seat AS bigint),
                   q.plan_code, q.price_revision, p.member_limit, :occupied, q.total_amount_won,
                   q.vat_amount_won, p.vat_rate_bp, p.terms_code, p.terms_version,
                   p.terms_content_hash, :version, :statement, :hash,
                   CAST(:eligible AS timestamptz), :now, :status, :round
              FROM billing_flat_rate_quote q
              JOIN billing_flat_rate_price_version p
                ON (p.plan_code, p.revision) = (q.plan_code, q.price_revision)
             WHERE q.id = :quote AND q.office_id = :office
            """)
        .param("id", contractId)
        .param("office", officeId)
        .param("kind", offer.kind().name())
        .param("quote", offer.quoteId())
        .param("membership", owner.membershipId())
        .param("user", owner.userId())
        .param("seat", draft.seatRevision(), Types.BIGINT)
        .param("occupied", offer.occupiedSeats())
        .param("version", offer.statementVersion())
        .param("statement", offer.statement())
        .param("hash", offer.statementHash())
        .param("eligible", offer.firstChargeEligibleAt(), Types.TIMESTAMP_WITH_TIMEZONE)
        .param("now", Timestamp.from(now))
        .param("status", offer.status())
        .param("round", round)
        .update();
    if (!offer.checkItems().isEmpty()) {
      generalEvidence.record(
          owner,
          contractId,
          null,
          subscriptionId,
          offer.termsVersion(),
          offer.monthlyAmountWon(),
          now,
          null,
          new Statement(
              offer.statementVersion(),
              offer.statement(),
              offer.statementHash(),
              offer.checkItems()));
    }
    Contract confirmed =
        stored(officeId)
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION))
            .contract();
    noticeDispatcher.contractConfirmed(
        officeId,
        offer.kind() == Kind.GENERAL_FIRST_PAID,
        offer.planName(),
        offer.memberLimit(),
        offer.monthlyAmountWon(),
        offer.vatAmountWon(),
        toInstant(offer.firstChargeEligibleAt()),
        offer.termsVersion(),
        offer.statement());
    return confirmed;
  }

  private Draft requireDraft(StaffPrincipal owner, UUID requestedQuote, Instant now) {
    long officeId = owner.officeId();
    String inForceVersion =
        terms
            .findInForceByCode(PurchaseConsentService.PURCHASE_TERMS_CODE)
            .orElseThrow(() -> new BusinessException(ErrorCode.FEATURE_NOT_OPEN))
            .version();
    Optional<TrialBinding> trial = trialBinding(officeId, now, inForceVersion);
    Kind kind;
    UUID quoteId;
    Long seatRevision;
    Instant eligibleAt;
    TrialBinding binding = null;
    boolean trialQuote = false;
    if (trial.isPresent()) {
      binding = trial.get();
      if (!binding.inFreePeriod() && !binding.afterFreePeriod()) {
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      }
      kind = Kind.LAUNCH_TRIAL_CONTINUATION;
      trialQuote = binding.inFreePeriod() && binding.quoteCurrent();
      quoteId = trialQuote || requestedQuote == null ? binding.quoteId() : requestedQuote;
      seatRevision = binding.seatRevision();
      eligibleAt = binding.endsAt();
    } else {
      if (requestedQuote == null) {
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      }
      access.requireContractable(officeId, now);
      kind = Kind.GENERAL_FIRST_PAID;
      quoteId = requestedQuote;
      seatRevision = null;
      eligibleAt = null;
    }
    QuoteTerms quote =
        requireQuoteTerms(owner, quoteId, resubscriptions.contractableSince(officeId, now), now);
    if (!inForceVersion.equals(quote.termsVersion())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (binding != null
        && (quote.planCode() != binding.planCode()
            || quote.memberLimit() != binding.memberLimit())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    long occupied =
        jdbc.sql("SELECT billing_count_office_seats(:office)")
            .param("office", officeId)
            .query(Long.class)
            .single();
    if (occupied < 1) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (occupied > quote.memberLimit()) {
      throw new BusinessException(ErrorCode.OFFICE_SEAT_LIMIT_EXCEEDED);
    }
    Long trialAmount =
        binding == null || trialQuote || binding.seatAmountWon() == quote.monthlyAmountWon()
            ? null
            : binding.seatAmountWon();
    boolean afterFree = binding != null && binding.afterFreePeriod();
    String statementVersion;
    String statement;
    List<CheckItem> checkItems = List.of();
    if (kind == Kind.LAUNCH_TRIAL_CONTINUATION && trialQuote) {
      statementVersion = STATEMENT_VERSION;
      statement =
          trialStatement(
              quote.planName(),
              quote.memberLimit(),
              quote.monthlyAmountWon(),
              quote.vatAmountWon(),
              displayDate(eligibleAt),
              quote.termsVersion());
    } else if (kind == Kind.LAUNCH_TRIAL_CONTINUATION) {
      statementVersion = CURRENT_TERMS_STATEMENT_VERSION;
      statement =
          currentTermsTrialStatement(
              quote.planName(),
              quote.memberLimit(),
              quote.monthlyAmountWon(),
              quote.vatAmountWon(),
              trialAmount,
              displayDate(eligibleAt),
              afterFree,
              quote.termsVersion());
    } else {
      Statement general =
          generalEvidence.contract(
              officeId,
              quote.planName(),
              quote.memberLimit(),
              quote.monthlyAmountWon(),
              quote.vatAmountWon(),
              quote.termsVersion(),
              now);
      statementVersion = general.version();
      statement = general.text();
      checkItems = general.checkItems();
    }
    return new Draft(
        seatRevision,
        new Offer(
            kind,
            kind.status,
            quoteId,
            quote.planCode(),
            quote.planName(),
            quote.priceRevision(),
            quote.memberLimit(),
            occupied,
            quote.monthlyAmountWon(),
            quote.vatAmountWon(),
            true,
            quote.termsVersion(),
            quote.termsContentHash(),
            quote.termsUrl(),
            toDisplayOffset(eligibleAt),
            statementVersion,
            statement,
            sha256(statement),
            binding != null && !binding.quoteId().equals(quoteId),
            afterFree,
            trialAmount,
            checkItems));
  }

  private Optional<TrialBinding> trialBinding(long officeId, Instant now, String inForceTerms) {
    return jdbc.sql(
            """
            SELECT e.quote_id, e.seat_revision, g.free_ends_at, st.plan_code AS seat_plan,
                   st.member_limit AS seat_limit, st.monthly_amount_won AS seat_amount,
                   st.plan_code = p.plan_code AND st.member_limit = p.member_limit
                       AND st.monthly_amount_won = p.displayed_monthly_amount_won
                       AND (st.terms_code, st.terms_version, st.terms_content_hash)
                           = (p.terms_code, p.terms_version, p.terms_content_hash)
                       AND p.terms_version = :terms
                       AND NOT EXISTS (
                           SELECT FROM billing_flat_rate_price_version newer
                            WHERE newer.plan_code = p.plan_code AND newer.effective_at <= :now
                              AND (newer.effective_at, newer.revision) > (p.effective_at, p.revision))
                       AS quote_current,
                   st.expires_at IS NULL AND s.trial_ends_at = g.free_ends_at
                       AND g.status = 'ACTIVE' AND :now < g.free_ends_at AND s.status = 'TRIAL'
                       AS in_free,
                   st.expires_at IS NULL AND s.trial_ends_at = g.free_ends_at
                       AND g.status = 'CONVERSION_PENDING' AND :now >= g.free_ends_at
                       AND s.status = 'PRE_PAYMENT' AND s.ended_at IS NULL
                       AS after_free
              FROM billing_launch_trial_entitlement e
              JOIN billing_flat_rate_quote q ON q.id = e.quote_id AND q.office_id = e.office_id
              JOIN billing_flat_rate_price_version p
                ON (p.plan_code, p.revision) = (q.plan_code, q.price_revision)
              JOIN billing_office_seat_term st
                ON st.office_id = e.office_id AND st.revision = e.seat_revision
              JOIN promotion_grant g ON g.id = e.grant_id AND g.office_id = e.office_id
              JOIN subscription s ON s.id = e.subscription_id AND s.office_id = e.office_id
             WHERE e.office_id = :office
            """)
        .param("office", officeId)
        .param("now", Timestamp.from(now))
        .param("terms", inForceTerms)
        .query(
            (rs, row) ->
                new TrialBinding(
                    rs.getBoolean("quote_current"),
                    rs.getBoolean("in_free"),
                    rs.getBoolean("after_free"),
                    rs.getObject("quote_id", UUID.class),
                    rs.getLong("seat_revision"),
                    instant(rs, "free_ends_at"),
                    PlanCode.valueOf(rs.getString("seat_plan")),
                    rs.getInt("seat_limit"),
                    rs.getLong("seat_amount")))
        .optional();
  }

  private QuoteTerms requireQuoteTerms(
      StaffPrincipal owner, UUID quoteId, Optional<Instant> endedAt, Instant now) {
    QuoteTerms quote =
        jdbc.sql(
                """
                SELECT q.plan_code, q.price_revision, q.total_amount_won, q.vat_amount_won,
                       p.member_limit, p.terms_version, p.terms_content_hash, t.document_url,
                       sp.display_name,
                       q.accepted_at IS NOT NULL AND q.accepted_at <= :now
                           AND p.vat_included AND q.total_amount_won = p.displayed_monthly_amount_won
                           AND p.effective_at <= :now AND t.content_hash = p.terms_content_hash
                           AND NOT EXISTS (
                               SELECT FROM billing_flat_rate_price_version newer
                                WHERE newer.plan_code = p.plan_code AND newer.effective_at <= :now
                                  AND (newer.effective_at, newer.revision) > (p.effective_at, p.revision))
                           AND CASE WHEN CAST(:ended AS timestamptz) IS NULL THEN NOT EXISTS (
                               SELECT FROM billing_invoice i
                                 LEFT JOIN subscription s ON s.id = i.subscription_id
                                WHERE i.invoice_kind = 'SUBSCRIPTION'
                                  AND (i.office_id = q.office_id OR s.office_id = q.office_id))
                               ELSE q.accepted_at >= CAST(:ended AS timestamptz) AND NOT EXISTS (
                               SELECT FROM billing_flat_rate_contract c WHERE c.quote_id = q.id)
                               END
                           AS valid
                  FROM billing_flat_rate_quote q
                  JOIN billing_flat_rate_price_version p
                    ON (p.plan_code, p.revision) = (q.plan_code, q.price_revision)
                  JOIN terms_catalog t ON (t.terms_code, t.terms_version) = (p.terms_code, p.terms_version)
                  JOIN billing_seat_plan sp ON sp.code = p.plan_code
                 WHERE q.id = :quote AND q.office_id = :office
                   AND q.quoted_by_membership_id = :membership
                """)
            .param("quote", quoteId)
            .param("office", owner.officeId())
            .param("membership", owner.membershipId())
            .param("now", Timestamp.from(now))
            .param("ended", endedAt.map(Timestamp::from).orElse(null), Types.TIMESTAMP)
            .query(
                (rs, row) ->
                    new QuoteTerms(
                        rs.getBoolean("valid"),
                        PlanCode.valueOf(rs.getString("plan_code")),
                        rs.getString("display_name"),
                        rs.getInt("price_revision"),
                        rs.getInt("member_limit"),
                        rs.getLong("total_amount_won"),
                        rs.getLong("vat_amount_won"),
                        rs.getString("terms_version"),
                        rs.getString("terms_content_hash").trim(),
                        rs.getString("document_url")))
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (!quote.valid()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return quote;
  }

  private Optional<Stored> stored(long officeId) {
    boolean generalOpen = context.generalFirstPaidOpenFor(officeId);
    return jdbc.sql(
            """
            SELECT c.id, c.kind, c.quote_id, c.confirmed_by_membership_id, c.plan_code,
                   c.price_revision, c.member_limit, c.occupied_seats, c.monthly_amount_won,
                   c.vat_amount_won, c.terms_version, c.terms_content_hash, c.statement_version,
                   c.statement_text, c.statement_hash, c.confirmed_at, c.status,
                   billing_flat_rate_contract_charge_not_before(c.office_id) AS charge_not_before
              FROM billing_flat_rate_contract c
             WHERE c.office_id = :office
               AND c.kind IN ('LAUNCH_TRIAL_CONTINUATION', 'GENERAL_FIRST_PAID')
               AND NOT billing_flat_rate_contract_ended(c.id)
               AND (c.kind = 'LAUNCH_TRIAL_CONTINUATION' OR EXISTS (
                   SELECT FROM billing_launch_promotion_enrollment e
                    WHERE e.office_id = c.office_id AND e.status = 'INELIGIBLE' AND e.offer = 'NONE'))
            """)
        .param("office", officeId)
        .query(
            (rs, row) ->
                new Stored(
                    rs.getLong("confirmed_by_membership_id"),
                    new Contract(
                        rs.getObject("id", UUID.class),
                        Kind.valueOf(rs.getString("kind")),
                        rs.getObject("quote_id", UUID.class),
                        PlanCode.valueOf(rs.getString("plan_code")),
                        rs.getInt("price_revision"),
                        rs.getInt("member_limit"),
                        rs.getLong("occupied_seats"),
                        rs.getLong("monthly_amount_won"),
                        rs.getLong("vat_amount_won"),
                        true,
                        rs.getString("terms_version"),
                        rs.getString("terms_content_hash").trim(),
                        rs.getString("statement_version"),
                        rs.getString("statement_text"),
                        rs.getString("statement_hash").trim(),
                        toDisplayOffset(instant(rs, "confirmed_at")),
                        Kind.GENERAL_FIRST_PAID.name().equals(rs.getString("kind")) && !generalOpen
                            ? null
                            : toDisplayOffset(instant(rs, "charge_not_before")),
                        rs.getString("status"),
                        false)))
        .optional();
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

  static String trialStatement(
      String planName,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      LocalDate firstChargeDate,
      String termsVersion) {
    return String.format(
        Locale.KOREA,
        "%s 정액 요금제(업무 이용 정원 %d명) 유료 계약을 확정합니다. 월 이용료는 %,d원(부가가치세 %,d원 포함)입니다. 출시 무료 이용 기간이"
            + " 끝나는 %d년 %d월 %d일 이후에도 이용하려면 그때 유료 이어가기를 직접 선택해 동의하고 첫 결제를 승인해야 하며, 무료 기간이 끝나도"
            + " 자동으로 전환되거나 결제되지 않습니다. 구독 구매 약관 %s에 동의합니다. 이 확정으로 결제가 실행되지 않으며, 실제 결제는"
            + " 무료 종료 뒤 대표가 직접 승인한 뒤에만 시작됩니다.",
        planName,
        memberLimit,
        monthlyAmountWon,
        vatAmountWon,
        firstChargeDate.getYear(),
        firstChargeDate.getMonthValue(),
        firstChargeDate.getDayOfMonth(),
        termsVersion);
  }

  static String generalStatement(
      String planName,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      String termsVersion) {
    return String.format(
        Locale.KOREA,
        "%s 정액 요금제(업무 이용 정원 %d명) 첫 유료 계약을 신청합니다. 월 이용료는 %,d원(부가가치세 %,d원 포함)입니다. 구독 구매 약관 %s에"
            + " 동의합니다. 이 신청으로 결제가 실행되지 않으며, 유료 이용 대상 확인과 별도 결제 승인을 거친 뒤 첫 결제일과 이용 시작일을 미리 안내합니다.",
        planName,
        memberLimit,
        monthlyAmountWon,
        vatAmountWon,
        termsVersion);
  }

  static String currentTermsTrialStatement(
      String planName,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      Long trialQuoteAmountWon,
      LocalDate freeEndDate,
      boolean afterFreePeriod,
      String termsVersion) {
    String priceChange =
        trialQuoteAmountWon == null
            ? ""
            : String.format(
                Locale.KOREA, " 출시 무료 이용을 시작할 때 안내한 월 %,d원에서 바뀐 금액입니다.", trialQuoteAmountWon);
    String period =
        afterFreePeriod
            ? String.format(
                Locale.KOREA,
                " 출시 무료 이용 기간은 %d년 %d월 %d일에 끝났습니다. 유료로 이어가려면 이 확정 뒤 자동 갱신 결제에 따로 동의하고 첫 결제를 직접 승인해야"
                    + " 하며, 첫 결제가 성공하기 전에는 유료 이용이 시작되지 않고 어떤 금액도 청구되지 않습니다.",
                freeEndDate.getYear(),
                freeEndDate.getMonthValue(),
                freeEndDate.getDayOfMonth())
            : String.format(
                Locale.KOREA,
                " 출시 무료 이용 기간이 끝나는 %d년 %d월 %d일 이후에도 이용하려면 그때 유료 이어가기를 직접 선택해 동의하고 첫 결제를 승인해야 하며,"
                    + " 무료 기간이 끝나도 자동으로 전환되거나 결제되지 않습니다.",
                freeEndDate.getYear(),
                freeEndDate.getMonthValue(),
                freeEndDate.getDayOfMonth());
    return String.format(
            Locale.KOREA,
            "%s 정액 요금제(업무 이용 정원 %d명) 유료 계약을 현재 시행 중인 가격표와 약관 기준으로 확정합니다. 월 이용료는 %,d원(부가가치세 %,d원"
                + " 포함)입니다.",
            planName,
            memberLimit,
            monthlyAmountWon,
            vatAmountWon)
        + priceChange
        + period
        + " 구독 구매 약관 "
        + termsVersion
        + "에 동의합니다. 이 확정으로 결제가 실행되지 않습니다.";
  }

  static String generalFirstPaidStatement(
      String planName,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      String termsVersion) {
    return String.format(
        Locale.KOREA,
        "%s 정액 요금제(업무 이용 정원 %d명) 첫 유료 계약을 확정합니다. 월 이용료는 %,d원(부가가치세 %,d원 포함)이며 무료 이용 기간은 없습니다. 구독 구매"
            + " 약관 %s에 동의합니다. 이 확정으로 결제가 실행되지 않습니다. 유료 이용을 시작하려면 이 확정 뒤 자동 갱신 결제에 따로 동의하고 첫 결제를 직접"
            + " 승인해야 하며, 첫 결제가 성공하기 전에는 유료 이용이 시작되지 않고 어떤 금액도 청구되지 않습니다.",
        planName,
        memberLimit,
        monthlyAmountWon,
        vatAmountWon,
        termsVersion);
  }

  static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  private static Instant toInstant(OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }

  public enum Kind {
    LAUNCH_TRIAL_CONTINUATION("AWAITING_CHARGE_APPROVAL"),
    GENERAL_FIRST_PAID("AWAITING_PAID_ELIGIBILITY_APPROVAL");

    private final String status;

    Kind(String status) {
      this.status = status;
    }
  }

  private record TrialBinding(
      boolean quoteCurrent,
      boolean inFreePeriod,
      boolean afterFreePeriod,
      UUID quoteId,
      long seatRevision,
      Instant endsAt,
      PlanCode planCode,
      int memberLimit,
      long seatAmountWon) {}

  private record QuoteTerms(
      boolean valid,
      PlanCode planCode,
      String planName,
      int priceRevision,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      String termsVersion,
      String termsContentHash,
      String termsUrl) {}

  private record Draft(Long seatRevision, Offer offer) {}

  private record Stored(long membershipId, Contract contract) {}

  public record ConfirmRequest(
      UUID quoteId,
      String termsVersion,
      String termsContentHash,
      long monthlyAmountWon,
      long vatAmountWon,
      int memberLimit,
      OffsetDateTime firstChargeEligibleAt,
      String statementHash,
      boolean confirmed,
      @JsonInclude(JsonInclude.Include.NON_NULL) List<Acknowledgement> acknowledgedCheckItems) {
    public ConfirmRequest(
        UUID quoteId,
        String termsVersion,
        String termsContentHash,
        long monthlyAmountWon,
        long vatAmountWon,
        int memberLimit,
        OffsetDateTime firstChargeEligibleAt,
        String statementHash,
        boolean confirmed) {
      this(
          quoteId,
          termsVersion,
          termsContentHash,
          monthlyAmountWon,
          vatAmountWon,
          memberLimit,
          firstChargeEligibleAt,
          statementHash,
          confirmed,
          null);
    }
  }

  public record Offer(
      Kind kind,
      String status,
      UUID quoteId,
      PlanCode planCode,
      String planName,
      int priceRevision,
      int memberLimit,
      long occupiedSeats,
      long monthlyAmountWon,
      long vatAmountWon,
      boolean vatIncluded,
      String termsVersion,
      String termsContentHash,
      String termsUrl,
      OffsetDateTime firstChargeEligibleAt,
      String statementVersion,
      String statement,
      String statementHash,
      boolean currentPriceRequote,
      boolean freePeriodEnded,
      Long trialQuoteMonthlyAmountWon,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) List<CheckItem> checkItems) {
    @Schema(
        description =
            "월 이용료의 공급가액·부가세·합계 분해. totalAmount는 monthlyAmountWon, vatAmount는 vatAmountWon과 같다")
    @JsonProperty(value = "amountBreakdown", access = JsonProperty.Access.READ_ONLY)
    public AmountBreakdown amountBreakdown() {
      return AmountBreakdown.ofStoredVat(monthlyAmountWon, vatAmountWon);
    }
  }

  public record Contract(
      UUID contractId,
      Kind kind,
      UUID quoteId,
      PlanCode planCode,
      int priceRevision,
      int memberLimit,
      long occupiedSeats,
      long monthlyAmountWon,
      long vatAmountWon,
      boolean vatIncluded,
      String termsVersion,
      String termsContentHash,
      String statementVersion,
      String statement,
      String statementHash,
      OffsetDateTime confirmedAt,
      OffsetDateTime firstChargeEligibleAt,
      String status,
      boolean chargeEnabled) {
    @Schema(
        description =
            "월 이용료의 공급가액·부가세·합계 분해. totalAmount는 monthlyAmountWon, vatAmount는 vatAmountWon과 같다")
    @JsonProperty(value = "amountBreakdown", access = JsonProperty.Access.READ_ONLY)
    public AmountBreakdown amountBreakdown() {
      return AmountBreakdown.ofStoredVat(monthlyAmountWon, vatAmountWon);
    }
  }

  public record ContractStatus(
      boolean enabled,
      Contract contract,
      Offer offer,
      boolean chargeEnabled,
      boolean newQuoteRequired,
      GeneralFirstPaidAccess.GeneralFirstPaid generalFirstPaid) {}
}
