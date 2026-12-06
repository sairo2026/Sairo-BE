package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.AuthFlowSupport.json;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class FlatRateQuoteIntegrationTest extends PaymentTestBase {

  private static final String PATH = "/api/subscriptions/flat-rate-quotes";
  private static final String PERSONAL = "{\"planCode\":\"PERSONAL\"}";

  @DynamicPropertySource
  static void enableQuoteAcceptanceOnly(DynamicPropertyRegistry registry) {
    registry.add("sairo.billing.flat-rate-quote-acceptance-enabled", () -> true);
    registry.add("sairo.billing.launch-offer-published", () -> true);
  }

  @Test
  void publicOfferRequiresAllApprovedPricesAndDoesNotEnablePurchases() throws Exception {
    String publicOffer = "/api/public/launch-offer";
    publish("PERSONAL", 1, 39000, 1, true, false);
    publish("PRO", 3, 59000, 1, true, false);
    mockMvc
        .perform(get(publicOffer))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.published").value(false))
        .andExpect(jsonPath("$.plans").isEmpty());

    publish("BUSINESS", 5, 79000, 1, true, false);
    var publishedOffer =
        mockMvc
            .perform(get(publicOffer))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.published").value(true))
            .andExpect(jsonPath("$.plans[0].memberLimit").value(1))
            .andExpect(jsonPath("$.plans[1].monthlyAmountWon").value(59000))
            .andExpect(jsonPath("$.plans[2].monthlyAmountWon").value(79000))
            .andExpect(jsonPath("$.plans[2].vatIncluded").value(true))
            .andExpect(jsonPath("$.businessMaxAvailableForInquiry").value(true))
            .andExpect(jsonPath("$.purchaseEnabled").value(false));
    if (TimeRules.displayDate(Instant.now()).isAfter(LocalDate.of(2027, 3, 31))) {
      publishedOffer.andExpect(jsonPath("$.plannedGeneralPromotion").doesNotExist());
    } else {
      publishedOffer
          .andExpect(jsonPath("$.plannedGeneralPromotion.joinedFrom").value("2026-12-07"))
          .andExpect(jsonPath("$.plannedGeneralPromotion.joinedThrough").value("2027-03-31"))
          .andExpect(jsonPath("$.plannedGeneralPromotion.freeCalendarMonths").value(3));
    }
    mockMvc
        .perform(get("/api/public/launch-promotion-policy"))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.joinedFrom").value("2026-12-07"))
        .andExpect(jsonPath("$.joinedThrough").value("2027-03-31"))
        .andExpect(jsonPath("$.freeCalendarMonths").value(3));
  }

  @Test
  void ownerCannotCreateAQuoteBeforeAPriceVersionIsInForce() throws Exception {
    assertError(
        mockMvc.perform(postRequest(PATH, PERSONAL).apply(cookieOf(owner()))),
        ErrorCode.FEATURE_NOT_OPEN);
    publish("PERSONAL", 1, 39000, 1, true, true);
    assertError(
        mockMvc.perform(postRequest(PATH, PERSONAL).apply(cookieOf(owner()))),
        ErrorCode.FEATURE_NOT_OPEN);
    assertOwnerOnly(postRequest(PATH, PERSONAL));
  }

  @Test
  void quoteAcceptancePreservesTheExactPriceAndTermsWithoutActivatingOrCharging() throws Exception {
    publish("PERSONAL", 1, 39000, 1, true, false);
    var owner = owner();
    var cookie = cookieOf(owner);
    var response =
        mockMvc
            .perform(
                postRequest(PATH, PERSONAL)
                    .apply(cookie)
                    .header("Idempotency-Key", "qa-flat-rate-quote"))
            .andExpect(status().isCreated())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.memberLimit").value(1))
            .andExpect(jsonPath("$.occupiedSeats").value(1))
            .andExpect(jsonPath("$.totalAmountWon").value(39000))
            .andExpect(jsonPath("$.vatAmountWon").value(3545))
            .andExpect(jsonPath("$.chargeEnabled").value(false))
            .andReturn();
    var quote = json(response);
    String id = quote.get("quoteId").asString();
    mockMvc
        .perform(
            postRequest(PATH, PERSONAL)
                .apply(cookie)
                .header("Idempotency-Key", "qa-flat-rate-quote"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.quoteId").value(id));
    String accept = PATH + "/" + id + "/accept";
    String body =
        acceptance(
            quote.get("termsVersion").asString(), quote.get("termsContentHash").asString(), 39000);
    assertError(
        mockMvc.perform(postRequest(accept, body).apply(cookieOf(owner()))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(postRequest(accept, body.replace("39000", "1")).apply(cookie)),
        ErrorCode.INVALID_REQUEST);
    var first =
        mockMvc
            .perform(postRequest(accept, body).apply(cookie))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.acceptedAt").isNotEmpty())
            .andReturn();
    mockMvc
        .perform(postRequest(accept, body).apply(cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.acceptedAt").value(json(first).get("acceptedAt").asString()));
    for (String table :
        new String[] {
          "billing_office_seat_term", "billing_invoice", "subscription_purchase_consent"
        }) {
      assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class)).isZero();
    }
  }

  @Test
  void officeMembershipIsCheckedAgainAndAReplacementPriceInvalidatesAnOpenQuote() throws Exception {
    assertThatThrownBy(() -> publish("PERSONAL", 1, 39000, 1, false, false))
        .isInstanceOf(DataIntegrityViolationException.class);
    publish("PERSONAL", 1, 39000, 1, true, false);
    var owner = owner();
    var cookie = cookieOf(owner);
    var quote = createPersonal(cookie);
    assertThat(quote.get("totalAmountWon").asLong()).isEqualTo(39000);
    String accept = PATH + "/" + quote.get("quoteId").asString() + "/accept";
    String body =
        acceptance(
            quote.get("termsVersion").asString(), quote.get("termsContentHash").asString(), 39000);
    memberIn(owner, OfficeMembershipRole.DEPUTY);
    assertError(
        mockMvc.perform(postRequest(accept, body).apply(cookie)),
        ErrorCode.OFFICE_SEAT_LIMIT_EXCEEDED);
    assertThatThrownBy(() -> publish("PERSONAL", 1, 40000, 2, true, false))
        .isInstanceOf(DataIntegrityViolationException.class);
    publish("PERSONAL", 1, 39000, 2, true, false);
    assertError(
        mockMvc.perform(postRequest(accept, body).apply(cookie)), ErrorCode.INVALID_TRANSITION);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT accepted_at IS NULL FROM billing_flat_rate_quote WHERE id = ?",
                Boolean.class,
                UUID.fromString(quote.get("quoteId").asString())))
        .isTrue();
  }

  private tools.jackson.databind.JsonNode createPersonal(Cookie cookie) throws Exception {
    return json(
        mockMvc
            .perform(postRequest(PATH, PERSONAL).apply(cookie))
            .andExpect(status().isCreated())
            .andReturn());
  }

  private void publish(
      String code, int limit, long displayed, int revision, boolean included, boolean future) {
    jdbcTemplate.update(
        """
        INSERT INTO billing_flat_rate_price_version
          (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included, vat_rate_bp,
           terms_code, terms_version, terms_content_hash, effective_at, approval_reference)
        SELECT ?, ?, ?, ?, ?, 1000, terms_code, terms_version, content_hash,
               greatest(effective_at, now() + (? * interval '1 hour')), 'synthetic-approved-price'
          FROM terms_catalog WHERE terms_code = 'SUBSCRIPTION_PURCHASE'
        """,
        code,
        revision,
        limit,
        displayed,
        included,
        future ? 24 : -1);
  }

  private static String acceptance(String version, String hash, int total) {
    return "{\"termsVersion\":\"%s\",\"termsContentHash\":\"%s\",\"totalAmountWon\":%d,\"agreed\":true}"
        .formatted(version, hash, total);
  }
}
