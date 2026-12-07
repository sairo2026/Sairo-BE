package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway.BillingKeyResult;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
@TestPropertySource(properties = "sairo.billing.blocked-card-issuers=51, 삼성")
class BillingKeyBlockedIssuerIntegrationTest extends BillingIntegrationTestBase {

  private static final String SESSION_URL = "/api/subscriptions/billing-key/session";
  private static final String KEY_URL = "/api/subscriptions/billing-key";

  @MockitoSpyBean private StubPaymentGateway gateway;

  @BeforeEach
  void seedTerms() {
    fixtures.cardNoticeTerms(BillingFixtures.CARD_NOTICE_VERSION);
  }

  private String openSession(Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(postRequest(SESSION_URL, "{}").apply(cookie))
                .andExpect(status().isOk())
                .andReturn())
        .get("customerKey")
        .asString();
  }

  private static String registerBody(String customerKey) {
    return "{\"authKey\":\"auth-key-1\",\"customerKey\":\""
        + customerKey
        + "\",\"cardNoticeVersion\":\""
        + BillingFixtures.CARD_NOTICE_VERSION
        + "\"}";
  }

  private boolean keyStored(TestData.Staff owner) {
    return Boolean.FALSE.equals(
        jdbcTemplate.queryForObject(
            "SELECT billing_key_encrypted IS NULL FROM billing_customer WHERE office_id = ?",
            Boolean.class,
            owner.office().getId()));
  }

  @Test
  void 승인_전_카드사의_카드는_422로_거절하고_발급된_빌링키를_지운다() throws Exception {
    for (String issuer : new String[] {"51", "삼성"}) {
      TestData.Staff owner = owner();
      fixtures.subscription(owner.office().getId()).status("PRE_PAYMENT").insert();
      Cookie cookie = cookieWithStepUp(owner);
      String customerKey = openSession(cookie);
      doReturn(new BillingKeyResult("stub-billing-" + customerKey, issuer, "1234-****-****-5678"))
          .when(gateway)
          .issueBillingKey(anyString(), anyString());

      assertError(
          mockMvc.perform(postRequest(KEY_URL, registerBody(customerKey)).apply(cookie)),
          ErrorCode.CARD_ISSUER_NOT_SUPPORTED);

      assertThat(keyStored(owner)).isFalse();
      assertThat(gateway.deletedBillingKeys()).contains("stub-billing-" + customerKey);
    }
  }

  @Test
  void 차단_목록에_없는_카드사의_카드는_등록된다() throws Exception {
    TestData.Staff owner = owner();
    fixtures.subscription(owner.office().getId()).status("PRE_PAYMENT").insert();
    Cookie cookie = cookieWithStepUp(owner);
    String customerKey = openSession(cookie);
    doReturn(new BillingKeyResult("stub-billing-" + customerKey, "41", "1234-****-****-5678"))
        .when(gateway)
        .issueBillingKey(anyString(), anyString());

    mockMvc
        .perform(postRequest(KEY_URL, registerBody(customerKey)).apply(cookie))
        .andExpect(status().isOk());

    assertThat(keyStored(owner)).isTrue();
  }
}
