package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
class VerifiedEmailRequiredIntegrationTest extends OpsConsoleTestBase {

  private static final String CONTRACT = "/api/subscriptions/flat-rate-contract";
  private static final String PAID_CONVERSION = "/api/subscriptions/flat-rate-paid-conversion";
  private static final String LAUNCH_CONTRACT = "/api/subscriptions/launch-paid-promotion/contract";
  private static final String LAUNCH_CONSENT = "/api/subscriptions/launch-paid-promotion/consent";

  @DynamicPropertySource
  static void enablePaidSteps(DynamicPropertyRegistry properties) {
    properties.add("sairo.billing.launch-paid-promotion-enabled", () -> true);
    properties.add("sairo.billing.launch-offer-published", () -> true);
    properties.add("sairo.billing.flat-rate-contract-confirmation-enabled", () -> true);
    properties.add("sairo.billing.flat-rate-paid-conversion-enabled", () -> true);
  }

  private static List<String[]> steps() {
    String id = UUID.randomUUID().toString();
    String hash = "0".repeat(64);
    String flat =
        "\"termsVersion\":\"v1\",\"monthlyAmountWon\":39000,\"vatAmountWon\":3545,\"memberLimit\":1,"
            + "\"statementHash\":\""
            + hash
            + "\",\"confirmed\":true";
    return List.of(
        new String[] {
          CONTRACT,
          "{\"quoteId\":\""
              + id
              + "\",\"termsContentHash\":\""
              + hash
              + "\",\"firstChargeEligibleAt\":\"2027-01-01T00:00:00+09:00\","
              + flat
              + "}"
        },
        new String[] {PAID_CONVERSION, "{\"contractId\":\"" + id + "\"," + flat + "}"},
        new String[] {
          LAUNCH_CONTRACT,
          "{\"planCode\":\"PERSONAL\",\"policyRevisionId\":1,\"monthlyAmountWon\":39000,"
              + "\"firstPaymentAmountWon\":0,\"discountPercent\":0,\"freeMonths\":0,\"memberLimit\":1,"
              + "\"termsVersion\":\"v1\",\"termsContentHash\":\""
              + hash
              + "\",\"statementHash\":\""
              + hash
              + "\",\"confirmed\":true,\"refundTermsAcknowledged\":true}"
        },
        new String[] {
          LAUNCH_CONSENT,
          "{\"contractId\":\""
              + id
              + "\",\"termsVersion\":\"v1\",\"monthlyAmountWon\":39000,"
              + "\"firstPaymentAmountWon\":0,\"statementHash\":\""
              + hash
              + "\",\"confirmed\":true,\"refundTermsAcknowledged\":true}"
        });
  }

  private long paidRows() {
    return count("SELECT count(*) FROM billing_flat_rate_contract")
        + count("SELECT count(*) FROM billing_flat_rate_paid_consent")
        + count("SELECT count(*) FROM subscription_purchase_consent")
        + count("SELECT count(*) FROM notification");
  }

  @Test
  void 인증된_로그인_이메일이_없는_대표는_유료_계약과_전환_동의를_422로_거절당하고_아무_기록도_남지_않는다() throws Exception {
    TestData.Staff kakaoOwner = staff(OfficeMembershipRole.OWNER);
    Cookie cookie = memberSession(kakaoOwner);

    for (String[] step : steps()) {
      assertError(post(step[0], step[1], cookie), ErrorCode.VERIFIED_EMAIL_REQUIRED);
    }

    assertThat(paidRows()).isZero();
  }

  @Test
  void 이메일이_인증되지_않은_로그인_이메일만_있어도_거절한다() throws Exception {
    TestData.Staff owner = verifiedStaff(OfficeMembershipRole.OWNER);
    jdbcTemplate.update(
        "UPDATE app_user SET email_verified_at = NULL WHERE id = ?", owner.user().getId());
    Cookie cookie = memberSession(owner);

    for (String[] step : steps()) {
      assertError(post(step[0], step[1], cookie), ErrorCode.VERIFIED_EMAIL_REQUIRED);
    }
  }

  @Test
  void 인증된_로그인_이메일이_있는_대표는_이_검사를_지나_기존_검증을_그대로_받는다() throws Exception {
    TestData.Staff owner = verifiedStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = memberSession(owner);

    for (String[] step : steps()) {
      ResultActions result = post(step[0], step[1], cookie);
      result.andExpect(
          r ->
              assertThat(r.getResponse().getContentAsString())
                  .doesNotContain("VERIFIED_EMAIL_REQUIRED"));
    }
  }

  @Test
  void 요청_형식_검증은_이메일_검사보다_먼저라서_기존_응답이_그대로다() throws Exception {
    Cookie cookie = memberSession(staff(OfficeMembershipRole.OWNER));

    for (String[] step : steps()) {
      assertError(
          post(step[0], step[1].replace("\"confirmed\":true", "\"confirmed\":false"), cookie),
          ErrorCode.INVALID_REQUEST);
    }
  }
}
