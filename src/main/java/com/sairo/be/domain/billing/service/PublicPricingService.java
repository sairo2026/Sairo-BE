package com.sairo.be.domain.billing.service;

import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.sairo.be.domain.billing.dto.response.PublicPricingResponse;
import com.sairo.be.domain.billing.mapper.BillingMapper;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.PriceScheduleRow;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.TrialEventRow;
import com.sairo.be.domain.billing.service.LaunchOfferService.Plan;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.legal.service.TermsVersionView;
import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.RequestRateLimiter;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class PublicPricingService {

  private static final String TERMS_CODE = "TOS";
  private static final String PRIVACY_CODE = "PRIVACY";
  private static final String REFUND_CODE = "REFUND_POLICY";

  private final BillingQueryRepository queryRepository;
  private final TermsCatalogService termsCatalogService;
  private final RequestRateLimiter rateLimiter;
  private final BillingProperties properties;
  private final Clock clock;
  private final LaunchOfferService launchOfferService;
  private final boolean legacyPublicPricingEnabled;

  public PublicPricingService(
      BillingQueryRepository queryRepository,
      TermsCatalogService termsCatalogService,
      RequestRateLimiter rateLimiter,
      BillingProperties properties,
      Clock clock,
      LaunchOfferService launchOfferService,
      @Value(
              "${sairo.billing.legacy-public-pricing-enabled:${sairo.billing.legacy-purchase-enabled:true}}")
          boolean legacyPublicPricingEnabled) {
    this.queryRepository = queryRepository;
    this.termsCatalogService = termsCatalogService;
    this.rateLimiter = rateLimiter;
    this.properties = properties;
    this.clock = clock;
    this.launchOfferService = launchOfferService;
    this.legacyPublicPricingEnabled = legacyPublicPricingEnabled;
  }

  @Transactional(readOnly = true)
  public PublicPricingResponse currentPricing(String clientIp) {
    rateLimiter.hit(BillingRateLimits.PUBLIC_PRICING_IP, clientIp);
    Instant now = clock.instant();
    Optional<List<Plan>> publishedPlans = launchOfferService.publishedPlans();
    if (publishedPlans.isPresent()) {
      return currentFlatRatePricing(publishedPlans.get());
    }
    if (!legacyPublicPricingEnabled) {
      throw new BusinessException(ErrorCode.PRICE_SCHEDULE_NOT_PUBLISHED);
    }
    PriceScheduleRow price =
        queryRepository
            .findStandardPriceAt(now)
            .orElseThrow(() -> new BusinessException(ErrorCode.PRICE_SCHEDULE_NOT_PUBLISHED));
    Optional<TrialEventRow> trial = queryRepository.findActiveGeneralTrialEvent(now);
    Optional<TermsVersionView> refund = termsCatalogService.findInForceByCode(REFUND_CODE);
    return BillingMapper.toPublicPricing(
        price,
        trial.orElse(null),
        refund.map(TermsVersionView::version).orElse(null),
        urlOf(TERMS_CODE, "/legal/terms"),
        refund.map(TermsVersionView::documentUrl).orElse("/legal/refund-policy"),
        urlOf(PRIVACY_CODE, "/legal/privacy"),
        properties.pricingImageUrl(),
        !properties.chargingStarted(),
        properties.vatRateBp());
  }

  private PublicPricingResponse currentFlatRatePricing(List<Plan> plans) {
    if (plans.size() != 3) {
      throw new BusinessException(ErrorCode.PRICE_SCHEDULE_NOT_PUBLISHED);
    }
    String image = properties.pricingImageUrl();
    if (image == null || image.isBlank()) {
      image = null;
    }
    var tiers = new ArrayList<PublicPricingResponse.PlanTier>(plans.size());
    var examples = new ArrayList<PublicPricingResponse.Example>();
    int minMembers = 1;
    Instant effectiveAt = plans.getFirst().effectiveAt().toInstant();
    for (Plan plan : plans) {
      tiers.add(
          new PublicPricingResponse.PlanTier(
              plan.planCode().equals("PERSONAL") ? "SOLO" : "TEAM",
              minMembers,
              plan.memberLimit(),
              plan.monthlyAmountWon(),
              plan.memberLimit(),
              null,
              image,
              plan.amountBreakdown()));
      for (int members = minMembers; members <= Math.min(plan.memberLimit(), 10); members++) {
        examples.add(
            new PublicPricingResponse.Example(
                members, plan.monthlyAmountWon(), plan.amountBreakdown()));
      }
      minMembers = plan.memberLimit() + 1;
      Instant priceEffectiveAt = plan.effectiveAt().toInstant();
      if (priceEffectiveAt.isAfter(effectiveAt)) {
        effectiveAt = priceEffectiveAt;
      }
    }
    Optional<TermsVersionView> refund = termsCatalogService.findInForceByCode(REFUND_CODE);
    String version =
        plans.stream()
            .map(plan -> Integer.toString(plan.priceRevision()))
            .collect(Collectors.joining("-", "flat-rate-", ""));
    return new PublicPricingResponse(
        version,
        toDisplayOffset(effectiveAt),
        "KRW",
        true,
        "MONTHLY_PREPAID",
        true,
        tiers,
        examples,
        new PublicPricingResponse.Enterprise(true, false),
        refund.map(TermsVersionView::version).orElse(null),
        null,
        new PublicPricingResponse.Links(
            urlOf(TERMS_CODE, "/legal/terms"),
            refund.map(TermsVersionView::documentUrl).orElse("/legal/refund-policy"),
            urlOf(PRIVACY_CODE, "/legal/privacy")),
        !properties.chargingStarted());
  }

  private String urlOf(String termsCode, String fallback) {
    return termsCatalogService
        .findInForceByCode(termsCode)
        .map(TermsVersionView::documentUrl)
        .orElse(fallback);
  }
}
