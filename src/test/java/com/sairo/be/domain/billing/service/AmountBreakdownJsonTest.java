package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.billing.dto.response.BillingInvoiceItemResponse;
import com.sairo.be.domain.billing.dto.response.PurchaseConsentPreviewResponse;
import com.sairo.be.domain.billing.dto.response.SubscriptionPurchaseConsentResponse;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.Quote;
import com.sairo.be.domain.billing.service.LaunchOfferService.PaidPromotionPlan;
import com.sairo.be.domain.billing.service.LaunchOfferService.Plan;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.Offer;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class AmountBreakdownJsonTest {

  private static final JsonMapper STRICT =
      JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

  private static void assertSums(JsonNode node) {
    assertThat(node.get("supplyAmount").asLong() + node.get("vatAmount").asLong())
        .isEqualTo(node.get("totalAmount").asLong());
  }

  @Test
  void 공개_정액_플랜은_기존_필드를_그대로_두고_분해를_더한다() {
    Plan plan =
        new Plan(
            "PRO", "프로", 1, 3, 59000, true, OffsetDateTime.parse("2026-12-01T00:00:00Z"), 1000);

    JsonNode node = STRICT.valueToTree(plan);

    assertThat(node.get("monthlyAmountWon").asLong()).isEqualTo(59000);
    assertThat(node.get("vatIncluded").asBoolean()).isTrue();
    assertThat(node.has("effectiveAt")).isFalse();
    assertThat(node.has("vatRateBp")).isFalse();
    assertThat(node.get("amountBreakdown").get("supplyAmount").asLong()).isEqualTo(53636);
    assertThat(node.get("amountBreakdown").get("vatAmount").asLong()).isEqualTo(5364);
    assertThat(node.get("amountBreakdown").get("totalAmount").asLong()).isEqualTo(59000);
  }

  @Test
  void 공개_프로모션_플랜은_월_금액과_첫_결제_금액을_각각_분해한다() {
    PaidPromotionPlan plan =
        new PaidPromotionPlan(
            "BUSINESS",
            "비즈니스",
            79000,
            39500,
            39500,
            3,
            237000,
            AmountBreakdown.flatRate(79000, 1000),
            AmountBreakdown.flatRate(39500, 1000));

    JsonNode node = STRICT.valueToTree(plan);

    assertThat(node.get("firstPaymentAmountWon").asLong()).isEqualTo(39500);
    assertThat(node.get("amountBreakdown").get("vatAmount").asLong()).isEqualTo(7182);
    assertThat(node.get("firstPaymentBreakdown").get("vatAmount").asLong()).isEqualTo(3591);
    assertThat(node.get("firstPaymentBreakdown").get("supplyAmount").asLong()).isEqualTo(35909);
    assertSums(node.get("amountBreakdown"));
    assertSums(node.get("firstPaymentBreakdown"));
  }

  @Test
  void 프로모션_제안은_저장될_부가세로_분해하고_멱등_재생이_새_필드에_깨지지_않는다() throws Exception {
    Offer offer =
        new Offer(
            1,
            PlanCode.PRO,
            "프로",
            1,
            3,
            1,
            59000,
            5364,
            true,
            50,
            29500,
            2682,
            29500,
            3,
            177000,
            "terms-1",
            "hash",
            "/legal/terms",
            "v1",
            "문구",
            "statement-hash",
            null);

    String json = STRICT.writeValueAsString(offer);
    JsonNode node = STRICT.readTree(json);

    assertThat(node.get("amountBreakdown").get("supplyAmount").asLong()).isEqualTo(53636);
    assertThat(node.get("firstPaymentBreakdown").get("supplyAmount").asLong()).isEqualTo(26818);
    assertThat(node.get("firstPaymentBreakdown").get("totalAmount").asLong()).isEqualTo(29500);
    assertThat(node.get("monthlyAmountWon").asLong()).isEqualTo(59000);
    assertThat(node.get("firstPaymentVatAmountWon").asLong()).isEqualTo(2682);
    assertThat(STRICT.readValue(json, Offer.class)).isEqualTo(offer);
    ObjectNode legacy = (ObjectNode) STRICT.readTree(json);
    legacy.remove("amountBreakdown");
    legacy.remove("firstPaymentBreakdown");
    assertThat(STRICT.readValue(legacy.toString(), Offer.class)).isEqualTo(offer);
  }

  @Test
  void 견적과_구형_동의_응답도_합계가_맞는_분해를_준다() throws Exception {
    Quote quote =
        new Quote(
            UUID.randomUUID(),
            PlanCode.BUSINESS,
            1,
            5,
            1,
            79000,
            true,
            79000,
            7182,
            "terms-1",
            "hash",
            "/legal/terms",
            OffsetDateTime.parse("2026-12-27T00:00:00Z"),
            OffsetDateTime.parse("2026-12-27T00:15:00Z"),
            null,
            true,
            false);
    JsonNode quoteNode = STRICT.valueToTree(quote);
    assertThat(quoteNode.get("amountBreakdown").get("supplyAmount").asLong()).isEqualTo(71818);
    assertSums(quoteNode.get("amountBreakdown"));
    assertThat(STRICT.readValue(STRICT.writeValueAsString(quote), Quote.class)).isEqualTo(quote);

    SubscriptionPurchaseConsentResponse consent =
        new SubscriptionPurchaseConsentResponse(
            "terms-1", 59000, 5363, 59000, OffsetDateTime.parse("2026-12-27T00:00:00Z"));
    JsonNode consentNode = STRICT.valueToTree(consent);
    assertThat(consentNode.get("vatAmount").asLong()).isEqualTo(5363);
    assertThat(consentNode.get("amountBreakdown").get("supplyAmount").asLong()).isEqualTo(53637);
    assertSums(consentNode.get("amountBreakdown"));

    PurchaseConsentPreviewResponse preview =
        new PurchaseConsentPreviewResponse(
            "terms-1",
            "TEAM",
            2,
            "v1",
            null,
            59000,
            5363,
            59000,
            null,
            null,
            null,
            null,
            true,
            "해지",
            "환불",
            List.of("a", "b"),
            Map.of());
    JsonNode previewNode = STRICT.valueToTree(preview);
    assertThat(previewNode.get("totalAmountInclVat").asLong()).isEqualTo(59000);
    assertThat(previewNode.get("amountBreakdown").get("totalAmount").asLong()).isEqualTo(59000);
    assertSums(previewNode.get("amountBreakdown"));
  }

  @Test
  void 청구서_목록_항목은_저장된_분해가_없으면_null로_나간다() {
    BillingInvoiceItemResponse item =
        new BillingInvoiceItemResponse(
            1L, null, null, null, null, 59000, 1, 59000, "PAID", 0, 59000, null);

    JsonNode node = STRICT.valueToTree(item);

    assertThat(node.get("amount").asLong()).isEqualTo(59000);
    assertThat(node.has("amountBreakdown")).isTrue();
    assertThat(node.get("amountBreakdown").isNull()).isTrue();
    assertThat(node.get("firstPaidServiceStart").isNull()).isTrue();
    assertThat(node.get("firstPaidServiceEnd").isNull()).isTrue();
  }
}
