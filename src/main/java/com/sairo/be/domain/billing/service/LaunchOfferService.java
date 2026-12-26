package com.sairo.be.domain.billing.service;

import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService.Revision;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService.Snapshot;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService.Status;
import com.sairo.be.domain.billing.service.LaunchPromotionPolicy.GeneralWindow;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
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
  private final LaunchPaidPromotionPolicyService paidPolicies;
  private final boolean publish;
  private final boolean enterpriseLeadIntakeEnabled;
  private final boolean quoteAcceptanceEnabled;
  private final boolean promotionEnabled;
  private final boolean launchPaidPromotionEnabled;
  private final boolean limitedIntroduction;
  private final LiveBillingOpenings openings;

  public LaunchOfferService(
      JdbcClient jdbc,
      TermsCatalogService terms,
      Clock clock,
      LaunchPromotionPolicyService policies,
      LaunchPaidPromotionPolicyService paidPolicies,
      @Value("${sairo.billing.launch-offer-published:false}") boolean publish,
      @Value("${sairo.support.enterprise-lead-intake-enabled:true}")
          boolean enterpriseLeadIntakeEnabled,
      @Value("${sairo.billing.flat-rate-quote-acceptance-enabled:false}")
          boolean quoteAcceptanceEnabled,
      @Value("${sairo.billing.launch-promotion-enabled:false}") boolean promotionEnabled,
      @Value("${sairo.billing.launch-paid-promotion-enabled:false}")
          boolean launchPaidPromotionEnabled,
      @Value("${sairo.billing.launch-paid-promotion-test-office-ids:}")
          java.util.List<Long> launchPaidPromotionTestOfficeIds,
      LiveBillingOpenings openings) {
    this.openings = openings;
    this.jdbc = jdbc;
    this.terms = terms;
    this.clock = clock;
    this.policies = policies;
    this.paidPolicies = paidPolicies;
    this.publish = publish;
    this.enterpriseLeadIntakeEnabled = enterpriseLeadIntakeEnabled;
    this.quoteAcceptanceEnabled = quoteAcceptanceEnabled;
    this.promotionEnabled = promotionEnabled;
    this.launchPaidPromotionEnabled = launchPaidPromotionEnabled;
    this.limitedIntroduction =
        !launchPaidPromotionEnabled
            && launchPaidPromotionTestOfficeIds != null
            && !launchPaidPromotionTestOfficeIds.isEmpty();
  }

  public OfferResponse current() {
    List<Plan> plans = publishedPlans().orElseGet(List::of);
    if (plans.size() != 3) {
      return withheld(limitedIntroduction());
    }
    return new OfferResponse(
        true,
        plans,
        enterpriseLeadIntakeEnabled,
        quoteAcceptanceEnabled,
        false,
        promotionEnabled ? policies.publishedGeneralWindow() : null,
        launchPaidPromotion(plans),
        limitedIntroduction());
  }

  Optional<List<Plan>> publishedPlans() {
    if (!publish) {
      return Optional.empty();
    }
    String termsVersion =
        terms
            .findInForceByCode(PurchaseConsentService.PURCHASE_TERMS_CODE)
            .map(document -> document.version())
            .orElse(null);
    if (termsVersion == null) {
      return Optional.of(List.of());
    }
    List<Plan> plans =
        jdbc.sql(
                """
                SELECT p.plan_code, s.display_name, p.revision, p.member_limit,
                       p.displayed_monthly_amount_won, p.vat_included, p.vat_rate_bp, p.effective_at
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
                        rs.getBoolean("vat_included"),
                        rs.getObject("effective_at", OffsetDateTime.class),
                        rs.getInt("vat_rate_bp")))
            .list();
    return Optional.of(plans);
  }

  /**
   * 공개 승인된 출시 유료 프로모션이다. 정책 개정의 공개 표시가 꺼져 있거나 예정·신청 중·정원 마감이 아니면 응답에서 뺀다. 공개 여부는 정책 데이터가 정하고, 실제 신청
   * 가능 여부({@code applicationOpen})는 신청 기간과 기능 스위치를 함께 본다. 금액은 지금 공개 가격에 정책 할인율을 적용한 서버 계산값이다.
   */
  private PaidPromotion launchPaidPromotion(List<Plan> plans) {
    Instant now = clock.instant();
    Snapshot snapshot = paidPolicies.snapshot(now);
    Revision revision = snapshot.revision();
    if (revision == null
        || !revision.publicVisible()
        || !(snapshot.status() == Status.SCHEDULED
            || snapshot.status() == Status.OPEN
            || snapshot.status() == Status.FULL)) {
      return null;
    }
    List<PaidPromotionPlan> promoted =
        plans.stream()
            .filter(plan -> revision.allowsPlan(plan.planCode()))
            .map(
                plan -> {
                  long first =
                      LaunchPaidPromotionSchedule.firstPaymentAmount(
                          plan.monthlyAmountWon(), revision.discountPercent());
                  return new PaidPromotionPlan(
                      plan.planCode(),
                      plan.displayName(),
                      plan.monthlyAmountWon(),
                      first,
                      plan.monthlyAmountWon() - first,
                      revision.freeMonths(),
                      plan.monthlyAmountWon() * revision.freeMonths(),
                      plan.amountBreakdown(),
                      AmountBreakdown.flatRate(first, plan.vatRateBp()));
                })
            .toList();
    return new PaidPromotion(
        snapshot.status().name(),
        launchPaidPromotionEnabled && snapshot.status() == Status.OPEN,
        launchPaidPromotionEnabled,
        revision.programCode(),
        toDisplayOffset(revision.applicationStartsAt()),
        toDisplayOffset(revision.applicationEndsAt()),
        toDisplayOffset(revision.firstPaymentDeadlineAt()),
        revision.discountPercent(),
        revision.freeMonths(),
        snapshot.remainingCapacity(),
        revision.publicTitle(),
        revision.publicDescription(),
        promoted);
  }

  private LimitedIntroduction limitedIntroduction() {
    return limitedIntroduction || (!launchPaidPromotionEnabled && openings.anyOpen())
        ? new LimitedIntroduction(true, "APPROVED_OFFICES_ONLY")
        : new LimitedIntroduction(false, null);
  }

  /** 옛 일반 무료 정책 요약은 신청 스위치와 공개 안내가 모두 켜져 있을 때만 보여 준다. 새 유료 프로모션 요약은 공개 안내만 켜져 있으면 함께 싣는다. */
  public LaunchPromotionPolicyService.PolicySummary publicPolicySummary() {
    OfferResponse offer = current();
    if (!promotionEnabled || !offer.published()) {
      return new LaunchPromotionPolicyService.PolicySummary(
          LaunchPromotionPolicyService.PublicStatus.NOT_SCHEDULED,
          null,
          null,
          "Asia/Seoul",
          null,
          null,
          null,
          null,
          null,
          offer.launchPaidPromotion());
    }
    return policies.publicSummary().withLaunchPaidPromotion(offer.launchPaidPromotion());
  }

  private static OfferResponse withheld(LimitedIntroduction limitedIntroduction) {
    return new OfferResponse(
        false, List.of(), false, false, false, null, null, limitedIntroduction);
  }

  public record OfferResponse(
      boolean published,
      List<Plan> plans,
      boolean businessMaxAvailableForInquiry,
      boolean quoteAcceptanceEnabled,
      boolean purchaseEnabled,
      GeneralWindow plannedGeneralPromotion,
      @JsonInclude(JsonInclude.Include.NON_NULL) PaidPromotion launchPaidPromotion,
      LimitedIntroduction limitedIntroduction) {}

  public record LimitedIntroduction(boolean active, String mode) {}

  /**
   * 출시 유료 프로모션 공개 요약이다. 신청 마감 {@code applicationEndsAt}은 그 시각 미만까지 신청할 수 있다는 뜻이다. 남은 정원이 비어 있으면 상한이
   * 없다.
   */
  public record PaidPromotion(
      String status,
      boolean applicationOpen,
      boolean applicationEnabled,
      String programCode,
      java.time.OffsetDateTime applicationStartsAt,
      java.time.OffsetDateTime applicationEndsAt,
      java.time.OffsetDateTime firstPaymentDeadlineAt,
      int firstPaymentDiscountPercent,
      int freeMonthsAfterFirstPayment,
      Integer remainingCapacity,
      String title,
      String description,
      List<PaidPromotionPlan> plans) {}

  public record PaidPromotionPlan(
      String planCode,
      String displayName,
      long monthlyAmountWon,
      long firstPaymentAmountWon,
      long discountAmountWon,
      int freeMonths,
      long freeBenefitAmountWon,
      @Schema(description = "월 이용료(정상가)의 공급가액·부가세·합계 분해. totalAmount는 monthlyAmountWon과 같다")
          AmountBreakdown amountBreakdown,
      @Schema(description = "첫 결제 금액의 공급가액·부가세·합계 분해. totalAmount는 firstPaymentAmountWon과 같다")
          AmountBreakdown firstPaymentBreakdown) {}

  public record Plan(
      String planCode,
      String displayName,
      int priceRevision,
      int memberLimit,
      long monthlyAmountWon,
      boolean vatIncluded,
      @JsonIgnore OffsetDateTime effectiveAt,
      @JsonIgnore int vatRateBp) {

    @Schema(description = "월 이용료의 공급가액·부가세·합계 분해. totalAmount는 monthlyAmountWon과 같다")
    @JsonProperty(value = "amountBreakdown", access = JsonProperty.Access.READ_ONLY)
    public AmountBreakdown amountBreakdown() {
      return AmountBreakdown.flatRate(monthlyAmountWon, vatRateBp);
    }
  }
}
