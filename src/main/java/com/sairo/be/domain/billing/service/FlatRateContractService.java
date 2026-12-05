package com.sairo.be.domain.billing.service;

import static com.sairo.be.global.support.TimeRules.displayDate;
import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.office.service.OfficeClosureMembershipService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.IdempotentRequests;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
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
public class FlatRateContractService {

  public static final String STATEMENT_VERSION = "FLAT_RATE_CONTRACT_V1";
  public static final String STATUS = "AWAITING_CHARGE_APPROVAL";
  private static final String OPERATION = "POST /api/subscriptions/flat-rate-contract";

  private final JdbcClient jdbc;
  private final Clock clock;
  private final AdvisoryLock locks;
  private final OfficeClosureMembershipService memberships;
  private final TermsCatalogService terms;
  private final IdempotentRequests idempotency;
  private final ObjectMapper mapper;
  private final boolean enabled;

  public FlatRateContractService(
      JdbcClient jdbc,
      Clock clock,
      AdvisoryLock locks,
      OfficeClosureMembershipService memberships,
      TermsCatalogService terms,
      IdempotentRequests idempotency,
      ObjectMapper mapper,
      @Value("${sairo.billing.flat-rate-contract-confirmation-enabled:false}") boolean enabled) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.locks = locks;
    this.memberships = memberships;
    this.terms = terms;
    this.idempotency = idempotency;
    this.mapper = mapper;
    this.enabled = enabled;
  }

  @Transactional(readOnly = true)
  public ContractStatus status(StaffPrincipal owner) {
    if (!hasActiveOwner(owner)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    Optional<Stored> existing = stored(owner.officeId());
    if (existing.isPresent()) {
      return new ContractStatus(enabled, existing.get().contract(), null, false);
    }
    if (!enabled) {
      return new ContractStatus(false, null, null, false);
    }
    try {
      return new ContractStatus(true, null, requireOffer(owner, now()), false);
    } catch (BusinessException e) {
      return new ContractStatus(true, null, null, false);
    }
  }

  @Transactional
  public Contract confirm(StaffPrincipal owner, ConfirmRequest request, String idempotencyKey) {
    if (!enabled) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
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
        jdbc.sql(
                "SELECT subscription_id FROM billing_launch_trial_entitlement WHERE office_id ="
                    + " :office")
            .param("office", officeId)
            .query(Long.class)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    locks.lockForTransaction("billing:subscription:" + subscriptionId);
    jdbc.sql("SELECT billing_lock_office_seats(:office)")
        .param("office", officeId)
        .query(Long.class)
        .single();

    Optional<Stored> existing = stored(officeId);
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

    Instant now = now();
    Offer offer = requireOffer(owner, now);
    if (!offer.quoteId().equals(request.quoteId())) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    if (request.monthlyAmountWon() != offer.monthlyAmountWon()
        || request.vatAmountWon() != offer.vatAmountWon()
        || request.memberLimit() != offer.memberLimit()
        || !offer.termsVersion().equals(request.termsVersion())
        || !offer.termsContentHash().equals(request.termsContentHash())
        || !offer.statementHash().equals(request.statementHash())
        || request.firstChargeEligibleAt() == null
        || !request
            .firstChargeEligibleAt()
            .toInstant()
            .equals(offer.firstChargeEligibleAt().toInstant())) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    jdbc.sql(
            """
            INSERT INTO billing_flat_rate_contract (id, office_id, quote_id,
                confirmed_by_membership_id, confirmed_by_user_id, seat_revision, plan_code,
                price_revision, member_limit, occupied_seats, monthly_amount_won, vat_amount_won,
                vat_rate_bp, terms_code, terms_version, terms_content_hash, statement_version,
                statement_text, statement_hash, first_charge_eligible_at, confirmed_at)
            SELECT :id, :office, e.quote_id, :membership, :user, e.seat_revision, q.plan_code,
                   q.price_revision, p.member_limit, :occupied, q.total_amount_won, q.vat_amount_won,
                   p.vat_rate_bp, p.terms_code, p.terms_version, p.terms_content_hash, :version,
                   :statement, :hash, :eligible, :now
              FROM billing_launch_trial_entitlement e
              JOIN billing_flat_rate_quote q ON q.id = e.quote_id AND q.office_id = e.office_id
              JOIN billing_flat_rate_price_version p
                ON (p.plan_code, p.revision) = (q.plan_code, q.price_revision)
             WHERE e.office_id = :office AND e.quote_id = :quote
            """)
        .param("id", UUID.randomUUID())
        .param("office", officeId)
        .param("quote", offer.quoteId())
        .param("membership", owner.membershipId())
        .param("user", owner.userId())
        .param("occupied", offer.occupiedSeats())
        .param("version", STATEMENT_VERSION)
        .param("statement", offer.statement())
        .param("hash", offer.statementHash())
        .param("eligible", Timestamp.from(offer.firstChargeEligibleAt().toInstant()))
        .param("now", Timestamp.from(now))
        .update();
    return stored(officeId).orElseThrow().contract();
  }

  private Offer requireOffer(StaffPrincipal owner, Instant now) {
    var inForce =
        terms
            .findInForceByCode(PurchaseConsentService.PURCHASE_TERMS_CODE)
            .orElseThrow(() -> new BusinessException(ErrorCode.FEATURE_NOT_OPEN));
    Candidate candidate =
        jdbc.sql(
                """
                SELECT e.quote_id, q.plan_code, q.price_revision, q.total_amount_won,
                       q.vat_amount_won, p.member_limit, p.terms_version, p.terms_content_hash,
                       t.document_url, sp.display_name, g.free_ends_at,
                       q.accepted_at IS NOT NULL AND q.accepted_at <= :now
                           AND p.vat_included AND q.total_amount_won = p.displayed_monthly_amount_won
                           AND p.effective_at <= :now AND t.content_hash = p.terms_content_hash
                           AND NOT EXISTS (
                               SELECT FROM billing_flat_rate_price_version newer
                                WHERE newer.plan_code = p.plan_code AND newer.effective_at <= :now
                                  AND (newer.effective_at, newer.revision) > (p.effective_at, p.revision))
                           AND st.expires_at IS NULL AND st.plan_code = p.plan_code
                           AND st.member_limit = p.member_limit
                           AND st.monthly_amount_won = p.displayed_monthly_amount_won
                           AND (st.terms_code, st.terms_version, st.terms_content_hash)
                               = (p.terms_code, p.terms_version, p.terms_content_hash)
                           AND g.status = 'ACTIVE' AND :now < g.free_ends_at
                           AND s.status = 'TRIAL' AND s.trial_ends_at = g.free_ends_at
                           AND NOT EXISTS (
                               SELECT FROM billing_invoice i
                                WHERE i.invoice_kind = 'SUBSCRIPTION'
                                  AND (i.office_id = e.office_id OR i.subscription_id = e.subscription_id))
                           AS valid
                  FROM billing_launch_trial_entitlement e
                  JOIN billing_flat_rate_quote q ON q.id = e.quote_id AND q.office_id = e.office_id
                  JOIN billing_flat_rate_price_version p
                    ON (p.plan_code, p.revision) = (q.plan_code, q.price_revision)
                  JOIN terms_catalog t ON (t.terms_code, t.terms_version) = (p.terms_code, p.terms_version)
                  JOIN billing_seat_plan sp ON sp.code = p.plan_code
                  JOIN billing_office_seat_term st
                    ON st.office_id = e.office_id AND st.revision = e.seat_revision
                  JOIN promotion_grant g ON g.id = e.grant_id AND g.office_id = e.office_id
                  JOIN subscription s ON s.id = e.subscription_id AND s.office_id = e.office_id
                 WHERE e.office_id = :office AND q.quoted_by_membership_id = :membership
                """)
            .param("office", owner.officeId())
            .param("membership", owner.membershipId())
            .param("now", Timestamp.from(now))
            .query(
                (rs, row) ->
                    new Candidate(
                        rs.getBoolean("valid"),
                        rs.getObject("quote_id", UUID.class),
                        PlanCode.valueOf(rs.getString("plan_code")),
                        rs.getString("display_name"),
                        rs.getInt("price_revision"),
                        rs.getInt("member_limit"),
                        rs.getLong("total_amount_won"),
                        rs.getLong("vat_amount_won"),
                        rs.getString("terms_version"),
                        rs.getString("terms_content_hash").trim(),
                        rs.getString("document_url"),
                        instant(rs, "free_ends_at")))
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    if (!candidate.valid() || !inForce.version().equals(candidate.termsVersion())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    long occupied =
        jdbc.sql("SELECT billing_count_office_seats(:office)")
            .param("office", owner.officeId())
            .query(Long.class)
            .single();
    if (occupied < 1) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (occupied > candidate.memberLimit()) {
      throw new BusinessException(ErrorCode.OFFICE_SEAT_LIMIT_EXCEEDED);
    }
    String statement =
        statement(
            candidate.planName(),
            candidate.memberLimit(),
            candidate.monthlyAmountWon(),
            candidate.vatAmountWon(),
            displayDate(candidate.trialEndsAt()),
            candidate.termsVersion());
    return new Offer(
        candidate.quoteId(),
        candidate.planCode(),
        candidate.planName(),
        candidate.priceRevision(),
        candidate.memberLimit(),
        occupied,
        candidate.monthlyAmountWon(),
        candidate.vatAmountWon(),
        true,
        candidate.termsVersion(),
        candidate.termsContentHash(),
        candidate.termsUrl(),
        toDisplayOffset(candidate.trialEndsAt()),
        STATEMENT_VERSION,
        statement,
        sha256(statement));
  }

  private Optional<Stored> stored(long officeId) {
    return jdbc.sql(
            """
            SELECT c.id, c.quote_id, c.confirmed_by_membership_id, c.plan_code, c.price_revision,
                   c.member_limit, c.occupied_seats, c.monthly_amount_won, c.vat_amount_won,
                   c.terms_version, c.terms_content_hash, c.statement_version, c.statement_text,
                   c.statement_hash, c.confirmed_at, c.status,
                   billing_flat_rate_contract_charge_not_before(c.office_id) AS charge_not_before
              FROM billing_flat_rate_contract c
             WHERE c.office_id = :office
            """)
        .param("office", officeId)
        .query(
            (rs, row) ->
                new Stored(
                    rs.getLong("confirmed_by_membership_id"),
                    new Contract(
                        rs.getObject("id", UUID.class),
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
                        toDisplayOffset(instant(rs, "charge_not_before")),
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

  static String statement(
      String planName,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      LocalDate firstChargeDate,
      String termsVersion) {
    return String.format(
        Locale.KOREA,
        "%s 정액 요금제(업무 이용 정원 %d명) 유료 계약을 확정합니다. 월 이용료는 %,d원(부가가치세 %,d원 포함)이며, 출시 무료 이용 기간이"
            + " 끝나는 %d년 %d월 %d일부터 매월 청구 대상이 됩니다. 구독 구매 약관 %s에 동의합니다. 이 확정으로 결제가 실행되지 않으며, 실제 결제는"
            + " 별도 결제 승인과 사전 안내를 거친 뒤에만 시작됩니다.",
        planName,
        memberLimit,
        monthlyAmountWon,
        vatAmountWon,
        firstChargeDate.getYear(),
        firstChargeDate.getMonthValue(),
        firstChargeDate.getDayOfMonth(),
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

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    return rs.getTimestamp(column).toInstant();
  }

  private record Candidate(
      boolean valid,
      UUID quoteId,
      PlanCode planCode,
      String planName,
      int priceRevision,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      String termsVersion,
      String termsContentHash,
      String termsUrl,
      Instant trialEndsAt) {}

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
      boolean confirmed) {}

  public record Offer(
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
      String statementHash) {}

  public record Contract(
      UUID contractId,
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
      boolean chargeEnabled) {}

  public record ContractStatus(
      boolean enabled, Contract contract, Offer offer, boolean chargeEnabled) {}
}
