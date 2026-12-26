package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.service.LiveBillingOpenings;
import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;

@IntegrationTest
class LiveBillingOfficeOpeningIntegrationTest extends OpsConsoleTestBase {

  private static final String OPS = "/api/ops/billing/live-billing-offices";
  private static final String CARD_SESSION = "/api/subscriptions/billing-key/session";
  private static final String PROMOTION = "/api/subscriptions/launch-paid-promotion";
  private static final long ENVIRONMENT_OFFICE = 987_654L;

  @Autowired private LiveChargingGuard guard;
  @MockitoSpyBean private LiveBillingOpenings openings;

  private Object originalLiveKey;
  private Object originalProperties;
  private Object originalOffices;
  private Object originalPublic;
  private Cookie billing;
  private TestData.Staff opened;
  private TestData.Staff other;

  @BeforeEach
  void liveEnvironmentWithEmptyAllowList() {
    originalLiveKey = ReflectionTestUtils.getField(guard, "liveKey");
    originalProperties = ReflectionTestUtils.getField(guard, "billingProperties");
    originalOffices = ReflectionTestUtils.getField(guard, "testOfficeIds");
    originalPublic = ReflectionTestUtils.getField(guard, "publicLiveBillingEnabled");
    ReflectionTestUtils.setField(guard, "liveKey", true);
    ReflectionTestUtils.setField(
        guard,
        "billingProperties",
        new BillingProperties(1000, Duration.ofMinutes(15), true, "", "", List.of()));
    ReflectionTestUtils.setField(guard, "testOfficeIds", Set.of(ENVIRONMENT_OFFICE));
    ReflectionTestUtils.setField(guard, "publicLiveBillingEnabled", false);

    BillingFixtures fixtures = new BillingFixtures(jdbcTemplate);
    fixtures.cardNoticeTerms(BillingFixtures.CARD_NOTICE_VERSION);
    billing = sessionOf(operator("박결제", OperatorRole.BILLING));
    opened = verifiedStaff(OfficeMembershipRole.OWNER);
    other = verifiedStaff(OfficeMembershipRole.OWNER);
    fixtures.subscription(opened.office().getId()).status("PRE_PAYMENT").insert();
    fixtures.subscription(other.office().getId()).status("PRE_PAYMENT").insert();
    clearInvocations(openings);
  }

  @AfterEach
  void restoreGuard() {
    ReflectionTestUtils.setField(guard, "liveKey", originalLiveKey);
    ReflectionTestUtils.setField(guard, "billingProperties", originalProperties);
    ReflectionTestUtils.setField(guard, "testOfficeIds", originalOffices);
    ReflectionTestUtils.setField(guard, "publicLiveBillingEnabled", originalPublic);
  }

  private Cookie memberWithStepUp(TestData.Staff staff) {
    Cookie cookie = memberSession(staff);
    grantStepUp(cookie);
    return cookie;
  }

  private void open(long officeId) throws Exception {
    stepUp(billing);
    post(OPS + "/" + officeId + "/open", "{\"reason\":\"현장 시연\"}", billing)
        .andExpect(status().isOk());
  }

  private void closeIt(long officeId) throws Exception {
    stepUp(billing);
    post(
            OPS + "/" + officeId + "/close",
            "{\"reason\":\"시연 종료\",\"confirmOpenPaidSubscription\":true}",
            billing)
        .andExpect(status().isOk());
  }

  @Test
  void 개방_전에는_카드_등록_세션과_첫_결제_가드가_모두_기능_미개방이다() throws Exception {
    assertError(post(CARD_SESSION, "{}", memberWithStepUp(opened)), ErrorCode.FEATURE_NOT_OPEN);
    assertFeatureNotOpen(opened.office().getId());
    assertThat(guard.officeAllowed(opened.office().getId())).isFalse();
  }

  @Test
  void 개방하면_그_사무소만_카드_등록과_첫_결제_가드를_통과하고_닫으면_다시_닫힌다() throws Exception {
    long openedId = opened.office().getId();
    long otherId = other.office().getId();
    open(openedId);

    post(CARD_SESSION, "{}", memberWithStepUp(opened)).andExpect(status().isOk());
    guard.requireChargeAllowed(openedId);
    assertError(post(CARD_SESSION, "{}", memberWithStepUp(other)), ErrorCode.FEATURE_NOT_OPEN);
    assertFeatureNotOpen(otherId);

    closeIt(openedId);

    assertError(post(CARD_SESSION, "{}", memberWithStepUp(opened)), ErrorCode.FEATURE_NOT_OPEN);
    assertFeatureNotOpen(openedId);
  }

  @Test
  void 개방은_프로모션_상태와_공개_안내에도_그_사무소만_반영된다() throws Exception {
    Cookie openedOwner = memberSession(opened);
    Cookie otherOwner = memberSession(other);
    mockMvc
        .perform(get(PROMOTION).cookie(openedOwner))
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.unavailableReason").value("FEATURE_OFF"));
    mockMvc
        .perform(get("/api/public/launch-offer"))
        .andExpect(jsonPath("$.limitedIntroduction.active").value(false));

    open(opened.office().getId());

    mockMvc
        .perform(get(PROMOTION).cookie(openedOwner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(true))
        .andExpect(jsonPath("$.unavailableReason").value(org.hamcrest.Matchers.not("FEATURE_OFF")));
    mockMvc
        .perform(get(PROMOTION).cookie(otherOwner))
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.unavailableReason").value("FEATURE_OFF"));
    mockMvc
        .perform(get("/api/public/launch-offer"))
        .andExpect(jsonPath("$.limitedIntroduction.active").value(true))
        .andExpect(jsonPath("$.limitedIntroduction.mode").value("APPROVED_OFFICES_ONLY"));

    closeIt(opened.office().getId());

    mockMvc
        .perform(get(PROMOTION).cookie(openedOwner))
        .andExpect(jsonPath("$.enabled").value(false));
    mockMvc
        .perform(get("/api/public/launch-offer"))
        .andExpect(jsonPath("$.limitedIntroduction.active").value(false));
  }

  @Test
  void DB로_열면_그_사무소만_자동_청구_배치_대상이_되고_첫_자동_청구는_열리지_않는다() throws Exception {
    assertThat(guard.canRunScheduledCharges()).isFalse();
    assertThat(guard.isBlockedForScheduledRun("billing-renewal")).isTrue();

    open(opened.office().getId());

    assertThat(guard.canRunScheduledCharges()).isTrue();
    assertThat(guard.isBlockedForScheduledRun("billing-renewal")).isFalse();
    assertThat(guard.officeAllowedForScheduledRun(opened.office().getId())).isTrue();
    assertThat(guard.officeAllowedForScheduledRun(other.office().getId())).isFalse();
    assertThat(guard.officeAllowedForScheduledFirstCharge(opened.office().getId())).isFalse();

    closeIt(opened.office().getId());

    assertThat(guard.canRunScheduledCharges()).isFalse();
    assertThat(guard.officeAllowedForScheduledRun(opened.office().getId())).isFalse();
  }

  @Test
  void 환경_목록으로_허용된_사무소는_DB를_조회하지_않고_통과한다() {
    guard.requireChargeAllowed(ENVIRONMENT_OFFICE);
    assertThat(guard.officeAllowed(ENVIRONMENT_OFFICE)).isTrue();

    verify(openings, never()).isOpen(anyLong());
  }

  private void assertFeatureNotOpen(long officeId) {
    assertThatThrownBy(() -> guard.requireChargeAllowed(officeId))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).getErrorCode())
        .isEqualTo(ErrorCode.FEATURE_NOT_OPEN);
  }
}
