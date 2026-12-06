package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.service.LaunchPromotionPolicy.GeneralWindow;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
@Transactional(readOnly = true)
public class LaunchOfferService {
  private final JdbcClient jdbc;
  private final TermsCatalogService terms;
  private final Clock clock;
  private final LaunchPromotionPolicyService policies;
  private final boolean publish;
  private final boolean quoteAcceptanceEnabled;
  private final boolean promotionEnabled;

  public LaunchOfferService(
      JdbcClient jdbc,
      TermsCatalogService terms,
      Clock clock,
      LaunchPromotionPolicyService policies,
      @Value("${sairo.billing.launch-offer-published:false}") boolean publish,
      @Value("${sairo.billing.flat-rate-quote-acceptance-enabled:false}")
          boolean quoteAcceptanceEnabled,
      @Value("${sairo.billing.launch-promotion-enabled:false}") boolean promotionEnabled) {
    this.jdbc = jdbc;
    this.terms = terms;
    this.clock = clock;
    this.policies = policies;
    this.publish = publish;
    this.quoteAcceptanceEnabled = quoteAcceptanceEnabled;
    this.promotionEnabled = promotionEnabled;
  }

  public OfferResponse current() {
    if (!publish) {
      return withheld();
    }
    String termsVersion =
        terms
            .findInForceByCode(PurchaseConsentService.PURCHASE_TERMS_CODE)
            .map(document -> document.version())
            .orElse(null);
    if (termsVersion == null) {
      return withheld();
    }
    List<Plan> plans =
        jdbc.sql(
                """
                SELECT p.plan_code, s.display_name, p.revision, p.member_limit,
                       p.displayed_monthly_amount_won, p.vat_included
                FROM billing_seat_plan s
                JOIN LATERAL (
                    SELECT * FROM billing_flat_rate_price_version v
                    WHERE v.plan_code = s.code AND v.effective_at <= :now
                    ORDER BY v.effective_at DESC, v.revision DESC LIMIT 1
                ) p ON true
                JOIN terms_catalog t ON t.terms_code = p.terms_code
                    AND t.terms_version = p.terms_version AND t.content_hash = p.terms_content_hash
                WHERE p.terms_version = :termsVersion AND p.vat_included
                ORDER BY p.member_limit
                """)
            .param("now", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
            .param("termsVersion", termsVersion)
            .query(
                (rs, row) ->
                    new Plan(
                        rs.getString("plan_code"),
                        rs.getString("display_name"),
                        rs.getInt("revision"),
                        rs.getInt("member_limit"),
                        rs.getLong("displayed_monthly_amount_won"),
                        rs.getBoolean("vat_included")))
            .list();
    if (plans.size() != 3) {
      return withheld();
    }
    return new OfferResponse(
        true,
        plans,
        true,
        quoteAcceptanceEnabled,
        false,
        promotionEnabled ? policies.publishedGeneralWindow() : null);
  }

  public LaunchPromotionPolicyService.PolicySummary publicPolicySummary() {
    if (!promotionEnabled || !current().published()) {
      return new LaunchPromotionPolicyService.PolicySummary(
          LaunchPromotionPolicyService.PublicStatus.NOT_SCHEDULED,
          null,
          null,
          "Asia/Seoul",
          null,
          null,
          null,
          null,
          null);
    }
    return policies.publicSummary();
  }

  private static OfferResponse withheld() {
    return new OfferResponse(false, List.of(), false, false, false, null);
  }

  public record OfferResponse(
      boolean published,
      List<Plan> plans,
      boolean businessMaxAvailableForInquiry,
      boolean quoteAcceptanceEnabled,
      boolean purchaseEnabled,
      GeneralWindow plannedGeneralPromotion) {}

  public record Plan(
      String planCode,
      String displayName,
      int priceRevision,
      int memberLimit,
      long monthlyAmountWon,
      boolean vatIncluded) {}
}
