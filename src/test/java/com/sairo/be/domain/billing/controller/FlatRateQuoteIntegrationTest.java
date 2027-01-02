package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.AuthFlowSupport.json;
import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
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
    registry.add("sairo.support.enterprise-lead-intake-enabled", () -> false);
  }

  @Test
  void publicOfferRequiresAllApprovedPricesAndDoesNotEnablePurchases() throws Exception {
    String publicOffer = "/api/public/launch-offer";
    String compatibilityPricing = "/api/public/pricing";
    fixtures.standardPrice("LEGACY-V", Instant.now().minusSeconds(3600));
    publish("PERSONAL", 1, 39000, 1, true, false);
    publish("PRO", 3, 59000, 1, true, false);
    mockMvc
        .perform(get(publicOffer))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.published").value(false))
        .andExpect(jsonPath("$.plans").isEmpty());
    assertError(mockMvc.perform(get(compatibilityPricing)), ErrorCode.PRICE_SCHEDULE_NOT_PUBLISHED);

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
            .andExpect(jsonPath("$.businessMaxAvailableForInquiry").value(false))
            .andExpect(jsonPath("$.purchaseEnabled").value(false));
    publishedOffer.andExpect(jsonPath("$.plannedGeneralPromotion").doesNotExist());
    mockMvc
        .perform(get(compatibilityPricing))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.priceVersion").value("flat-rate-1-1-1"))
        .andExpect(jsonPath("$.plans[0].planCode").value("SOLO"))
        .andExpect(jsonPath("$.plans[0].baseAmount").value(39_000))
        .andExpect(jsonPath("$.plans[1].planCode").value("TEAM"))
        .andExpect(jsonPath("$.plans[1].baseAmount").value(59_000))
        .andExpect(jsonPath("$.plans[1].maxMembers").value(3))
        .andExpect(jsonPath("$.plans[2].planCode").value("TEAM"))
        .andExpect(jsonPath("$.plans[2].baseAmount").value(79_000))
        .andExpect(jsonPath("$.plans[2].maxMembers").value(5))
        .andExpect(jsonPath("$.examples.length()").value(5))
        .andExpect(jsonPath("$.provisionalPrice").value(true));
    mockMvc
        .perform(get("/api/public/launch-promotion-policy"))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.status").value("NOT_SCHEDULED"))
        .andExpect(jsonPath("$.freeCalendarMonths").doesNotExist());
  }

  @Test
  void unavailableEnterpriseIntakeBlocksNewDataAndPreservesExistingLookups() throws Exception {
    String trackingKey = UUID.randomUUID().toString();
    Long leadId =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO enterprise_lead
              (company_name, contact_name, contact_phone, contact_email, branch_count,
               expected_seats, migration_needed, content, tracking_key_hash, status)
            VALUES ('Synthetic office', 'Contact', '010-0000-0000', 'lead@example.invalid',
                    1, 3, false, 'Existing synthetic inquiry', ?, 'RECEIVED')
            RETURNING id
            """,
            Long.class,
            HmacSupport.sha256Hex(trackingKey));

    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/enterprise-leads",
                """
                {"companyName":"Synthetic new office","contactName":"Contact",
                 "contactPhone":"010-0000-0000","contactEmail":"lead@example.invalid",
                 "branchCount":1,"expectedSeats":3,"migrationNeeded":false,
                 "content":"Synthetic grant check","acknowledgedNoticeVersion":"1",
                 "acknowledgedNoticeHash":"0"}
                """)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_lead", Long.class))
        .isEqualTo(1L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM enterprise_lead_status_history", Long.class))
        .isZero();
    mockMvc
        .perform(get("/api/enterprise-leads/" + leadId).header("X-Tracking-Key", trackingKey))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("RECEIVED"));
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
    assertThat(
            json(
                mockMvc
                    .perform(
                        postRequest(PATH, PERSONAL)
                            .apply(cookie)
                            .header("Idempotency-Key", "qa-flat-rate-quote"))
                    .andExpect(status().isCreated())
                    .andReturn()))
        .isEqualTo(quote);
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

  @Test
  void publicPricesExposeSupplyVatAndTotalForEveryPlanWithoutChangingExistingFields()
      throws Exception {
    publish("PERSONAL", 1, 39000, 1, true, false);
    publish("PRO", 3, 59000, 1, true, false);
    publish("BUSINESS", 5, 79000, 1, true, false);
    mockMvc
        .perform(get("/api/public/launch-offer"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.plans[0].monthlyAmountWon").value(39000))
        .andExpect(jsonPath("$.plans[0].vatIncluded").value(true))
        .andExpect(jsonPath("$.plans[0].amountBreakdown.totalAmount").value(39000))
        .andExpect(jsonPath("$.plans[0].amountBreakdown.vatAmount").value(3545))
        .andExpect(jsonPath("$.plans[0].amountBreakdown.supplyAmount").value(35455))
        .andExpect(jsonPath("$.plans[1].monthlyAmountWon").value(59000))
        .andExpect(jsonPath("$.plans[1].amountBreakdown.totalAmount").value(59000))
        .andExpect(jsonPath("$.plans[1].amountBreakdown.vatAmount").value(5364))
        .andExpect(jsonPath("$.plans[1].amountBreakdown.supplyAmount").value(53636))
        .andExpect(jsonPath("$.plans[2].monthlyAmountWon").value(79000))
        .andExpect(jsonPath("$.plans[2].amountBreakdown.totalAmount").value(79000))
        .andExpect(jsonPath("$.plans[2].amountBreakdown.vatAmount").value(7182))
        .andExpect(jsonPath("$.plans[2].amountBreakdown.supplyAmount").value(71818))
        .andExpect(jsonPath("$.plans[0].vatRateBp").doesNotExist())
        .andExpect(jsonPath("$.plans[0].effectiveAt").doesNotExist());
    mockMvc
        .perform(get("/api/public/pricing"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.vatIncluded").value(true))
        .andExpect(jsonPath("$.plans[0].baseAmount").value(39000))
        .andExpect(jsonPath("$.plans[0].baseAmountBreakdown.vatAmount").value(3545))
        .andExpect(jsonPath("$.plans[0].baseAmountBreakdown.supplyAmount").value(35455))
        .andExpect(jsonPath("$.plans[1].baseAmount").value(59000))
        .andExpect(jsonPath("$.plans[1].baseAmountBreakdown.vatAmount").value(5364))
        .andExpect(jsonPath("$.plans[1].baseAmountBreakdown.supplyAmount").value(53636))
        .andExpect(jsonPath("$.plans[2].baseAmount").value(79000))
        .andExpect(jsonPath("$.plans[2].baseAmountBreakdown.vatAmount").value(7182))
        .andExpect(jsonPath("$.plans[2].baseAmountBreakdown.supplyAmount").value(71818))
        .andExpect(jsonPath("$.examples[0].monthlyAmount").value(39000))
        .andExpect(jsonPath("$.examples[0].monthlyAmountBreakdown.totalAmount").value(39000))
        .andExpect(jsonPath("$.examples[0].monthlyAmountBreakdown.vatAmount").value(3545))
        .andExpect(jsonPath("$.examples[1].monthlyAmount").value(59000))
        .andExpect(jsonPath("$.examples[1].monthlyAmountBreakdown.vatAmount").value(5364))
        .andExpect(jsonPath("$.examples[3].monthlyAmount").value(79000))
        .andExpect(jsonPath("$.examples[3].monthlyAmountBreakdown.vatAmount").value(7182));
  }

  @Test
  void quoteBreakdownMatchesTheStoredQuoteVatForEveryPlan() throws Exception {
    publish("PERSONAL", 1, 39000, 1, true, false);
    publish("PRO", 3, 59000, 1, true, false);
    publish("BUSINESS", 5, 79000, 1, true, false);
    long[][] expected = {{39000, 3545, 35455}, {59000, 5364, 53636}, {79000, 7182, 71818}};
    String[] plans = {"PERSONAL", "PRO", "BUSINESS"};
    for (int index = 0; index < plans.length; index++) {
      var cookie = cookieOf(owner());
      var quote =
          json(
              mockMvc
                  .perform(
                      postRequest(PATH, "{\"planCode\":\"" + plans[index] + "\"}").apply(cookie))
                  .andExpect(status().isCreated())
                  .andExpect(jsonPath("$.totalAmountWon").value(expected[index][0]))
                  .andExpect(jsonPath("$.vatAmountWon").value(expected[index][1]))
                  .andExpect(jsonPath("$.amountBreakdown.totalAmount").value(expected[index][0]))
                  .andExpect(jsonPath("$.amountBreakdown.vatAmount").value(expected[index][1]))
                  .andExpect(jsonPath("$.amountBreakdown.supplyAmount").value(expected[index][2]))
                  .andReturn());
      Long storedVat =
          jdbcTemplate.queryForObject(
              "SELECT vat_amount_won FROM billing_flat_rate_quote WHERE id = ?",
              Long.class,
              UUID.fromString(quote.get("quoteId").asString()));
      assertThat(storedVat).isEqualTo(expected[index][1]);
      assertThat(
              quote.get("amountBreakdown").get("supplyAmount").asLong()
                  + quote.get("amountBreakdown").get("vatAmount").asLong())
          .isEqualTo(quote.get("totalAmountWon").asLong());
    }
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
