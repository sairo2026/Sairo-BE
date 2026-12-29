package com.sairo.be.domain.billing.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.IdempotentRequests;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@Service
public class FlatRateQuoteService {

  private static final String PURCHASE_TERMS = PurchaseConsentService.PURCHASE_TERMS_CODE;
  private static final String SELECT_QUOTE =
      """
      SELECT q.id, q.quoted_by_membership_id, q.occupied_seats, q.total_amount_won,
             q.vat_amount_won, q.quoted_at, q.expires_at, q.accepted_at, p.plan_code,
             p.revision, p.member_limit, p.displayed_monthly_amount_won, p.vat_included,
             p.terms_version, p.terms_content_hash, t.document_url
        FROM billing_flat_rate_quote q
        JOIN billing_flat_rate_price_version p
          ON p.plan_code = q.plan_code AND p.revision = q.price_revision
        JOIN terms_catalog t ON t.terms_code = p.terms_code AND t.terms_version = p.terms_version
       WHERE q.id = :id AND q.office_id = :office
      """;

  private final JdbcClient jdbc;
  private final TermsCatalogService terms;
  private final IdempotentRequests idempotency;
  private final ObjectMapper mapper;
  private final Clock clock;
  private final BillingContextService context;
  private final boolean acceptanceEnabled;

  public FlatRateQuoteService(
      JdbcClient jdbc,
      TermsCatalogService terms,
      IdempotentRequests idempotency,
      ObjectMapper mapper,
      Clock clock,
      BillingContextService context,
      @Value("${sairo.billing.flat-rate-quote-acceptance-enabled:false}")
          boolean acceptanceEnabled) {
    this.jdbc = jdbc;
    this.terms = terms;
    this.idempotency = idempotency;
    this.mapper = mapper;
    this.clock = clock;
    this.context = context;
    this.acceptanceEnabled = acceptanceEnabled;
  }

  @Transactional
  public Quote create(StaffPrincipal owner, QuoteRequest request, String idempotencyKey) {
    if (request.planCode() == null || request.planCode() == PlanCode.BUSINESS_MAX) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    return idempotency.execute(
        owner,
        "POST /api/subscriptions/flat-rate-quotes",
        idempotencyKey,
        mapper.valueToTree(request),
        Quote.class,
        () -> quote(owner, request.planCode()));
  }

  @Transactional
  public Quote accept(StaffPrincipal owner, UUID id, AcceptRequest request) {
    requireAcceptanceOpen(owner.officeId());
    lockSeats(owner.officeId());
    context.lockOpeningForTransaction(owner.officeId());
    requireAcceptanceOpen(owner.officeId());
    StoredQuote stored = requireQuote(owner.officeId(), id);
    Quote quote = stored.quote();
    if (stored.membershipId() != owner.membershipId()) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    if (!request.agreed()
        || request.totalAmountWon() != quote.totalAmountWon()
        || !quote.termsVersion().equals(request.termsVersion())
        || !quote.termsContentHash().equals(request.termsContentHash())) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    if (quote.acceptedAt() != null) {
      return quote;
    }
    OffsetDateTime now = now();
    Price price = requirePrice(quote.planCode(), now);
    if (!now.isBefore(quote.expiresAt()) || price.revision() != quote.priceRevision()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    requireCapacity(owner.officeId(), quote.memberLimit());
    jdbc.sql(
            "UPDATE billing_flat_rate_quote SET accepted_at = :now WHERE id = :id AND office_id ="
                + " :office")
        .param("now", now)
        .param("id", id)
        .param("office", owner.officeId())
        .update();
    return requireQuote(owner.officeId(), id).quote();
  }

  private void requireAcceptanceOpen(Long officeId) {
    if (!acceptanceOpenFor(officeId)) {
      throw GeneralFirstPaidAccess.notOpen(context, officeId);
    }
  }

  private boolean acceptanceOpenFor(Long officeId) {
    return acceptanceEnabled || context.generalFirstPaidOfficeOpen(officeId);
  }

  private static BusinessException basisNotPublished() {
    return GeneralFirstPaidAccess.refused(
        ErrorCode.FEATURE_NOT_OPEN, GeneralFirstPaidAccess.Reason.BASIS_NOT_PUBLISHED);
  }

  private Quote quote(StaffPrincipal owner, PlanCode plan) {
    lockSeats(owner.officeId());
    OffsetDateTime now = now();
    Price price = requirePrice(plan, now);
    long occupied = requireCapacity(owner.officeId(), price.memberLimit());
    long total = price.displayedMonthlyAmount();
    long vat =
        BigDecimal.valueOf(total)
            .multiply(BigDecimal.valueOf(price.vatRateBp()))
            .divide(BigDecimal.valueOf(10000L + price.vatRateBp()), 0, RoundingMode.HALF_UP)
            .longValueExact();
    UUID id = UUID.randomUUID();
    jdbc.sql(
            """
            INSERT INTO billing_flat_rate_quote
              (id, office_id, quoted_by_membership_id, plan_code, price_revision, occupied_seats,
               total_amount_won, vat_amount_won, quoted_at, expires_at)
            VALUES (:id, :office, :membership, :plan, :revision, :occupied, :total, :vat, :now, :expires)
            """)
        .param("id", id)
        .param("office", owner.officeId())
        .param("membership", owner.membershipId())
        .param("plan", plan.name())
        .param("revision", price.revision())
        .param("occupied", occupied)
        .param("total", total)
        .param("vat", vat)
        .param("now", now)
        .param("expires", now.plusMinutes(15))
        .update();
    return requireQuote(owner.officeId(), id).quote();
  }

  private Price requirePrice(PlanCode plan, OffsetDateTime now) {
    String currentTerms =
        terms
            .findInForceByCode(PURCHASE_TERMS)
            .orElseThrow(FlatRateQuoteService::basisNotPublished)
            .version();
    return jdbc.sql(
            """
            SELECT p.revision, p.member_limit, p.displayed_monthly_amount_won,
                   p.vat_rate_bp, p.terms_version, p.terms_content_hash = t.content_hash AS hash_matches
              FROM billing_flat_rate_price_version p
              JOIN terms_catalog t ON t.terms_code = p.terms_code AND t.terms_version = p.terms_version
             WHERE p.plan_code = :plan AND p.effective_at <= :now
             ORDER BY p.effective_at DESC, p.revision DESC LIMIT 1
            """)
        .param("plan", plan.name())
        .param("now", now)
        .query(
            (rs, number) -> {
              if (!rs.getBoolean("hash_matches")
                  || !currentTerms.equals(rs.getString("terms_version"))) {
                throw basisNotPublished();
              }
              return new Price(
                  rs.getInt("revision"),
                  rs.getInt("member_limit"),
                  rs.getLong("displayed_monthly_amount_won"),
                  rs.getInt("vat_rate_bp"));
            })
        .optional()
        .orElseThrow(FlatRateQuoteService::basisNotPublished);
  }

  private StoredQuote requireQuote(long officeId, UUID id) {
    boolean acceptanceOpen = acceptanceOpenFor(officeId);
    return jdbc.sql(SELECT_QUOTE)
        .param("id", id)
        .param("office", officeId)
        .query(
            (rs, row) ->
                new StoredQuote(
                    rs.getLong("quoted_by_membership_id"),
                    new Quote(
                        rs.getObject("id", UUID.class),
                        PlanCode.valueOf(rs.getString("plan_code")),
                        rs.getInt("revision"),
                        rs.getInt("member_limit"),
                        rs.getLong("occupied_seats"),
                        rs.getLong("displayed_monthly_amount_won"),
                        rs.getBoolean("vat_included"),
                        rs.getLong("total_amount_won"),
                        rs.getLong("vat_amount_won"),
                        rs.getString("terms_version"),
                        rs.getString("terms_content_hash").trim(),
                        rs.getString("document_url"),
                        rs.getObject("quoted_at", OffsetDateTime.class),
                        rs.getObject("expires_at", OffsetDateTime.class),
                        rs.getObject("accepted_at", OffsetDateTime.class),
                        acceptanceOpen,
                        false)))
        .optional()
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private void lockSeats(long office) {
    jdbc.sql("SELECT billing_lock_office_seats(:office)")
        .param("office", office)
        .query(Long.class)
        .single();
  }

  private long requireCapacity(long office, int limit) {
    long occupied =
        jdbc.sql("SELECT billing_count_office_seats(:office)")
            .param("office", office)
            .query(Long.class)
            .single();
    if (occupied == 0) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (occupied > limit) {
      throw new BusinessException(ErrorCode.OFFICE_SEAT_LIMIT_EXCEEDED);
    }
    return occupied;
  }

  private OffsetDateTime now() {
    return clock.instant().atOffset(ZoneOffset.UTC);
  }

  public enum PlanCode {
    PERSONAL,
    PRO,
    BUSINESS,
    BUSINESS_MAX
  }

  public record QuoteRequest(PlanCode planCode) {}

  public record AcceptRequest(
      long totalAmountWon, String termsVersion, String termsContentHash, boolean agreed) {}

  public record Quote(
      UUID quoteId,
      PlanCode planCode,
      int priceRevision,
      int memberLimit,
      long occupiedSeats,
      long displayedMonthlyAmountWon,
      boolean vatIncluded,
      long totalAmountWon,
      long vatAmountWon,
      String termsVersion,
      String termsContentHash,
      String termsUrl,
      OffsetDateTime quotedAt,
      OffsetDateTime expiresAt,
      OffsetDateTime acceptedAt,
      boolean acceptanceEnabled,
      boolean chargeEnabled) {
    @Schema(
        description =
            "견적 합계의 공급가액·부가세·합계 분해. totalAmount는 totalAmountWon, vatAmount는 vatAmountWon과 같다")
    @JsonProperty(value = "amountBreakdown", access = JsonProperty.Access.READ_ONLY)
    public AmountBreakdown amountBreakdown() {
      return AmountBreakdown.ofStoredVat(totalAmountWon, vatAmountWon);
    }
  }

  private record Price(int revision, int memberLimit, long displayedMonthlyAmount, int vatRateBp) {}

  private record StoredQuote(long membershipId, Quote quote) {}
}
