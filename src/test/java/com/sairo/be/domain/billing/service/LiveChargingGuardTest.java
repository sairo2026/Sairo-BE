package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class LiveChargingGuardTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-11-16T00:00:00Z"), ZoneOffset.UTC);

  private static BillingProperties properties(boolean started) {
    return new BillingProperties(
        1000, Duration.ofMinutes(15), started, "", "", java.util.List.of());
  }

  private static LiveChargingGuard guard(boolean started, String key) {
    return new LiveChargingGuard(properties(started), key, CLOCK);
  }

  @ParameterizedTest
  @ValueSource(strings = {"live_sk_example", "live_gsk_example", " live_sk_example", "sk_example"})
  void liveKeyRequiresExplicitLaunchSwitch(String key) {
    LiveChargingGuard blocked = guard(false, key);

    assertThat(blocked.canCharge()).isFalse();
    assertThatThrownBy(blocked::requireChargeAllowed)
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.INVALID_TRANSITION);
    assertThat(guard(true, key).canCharge()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"test_sk_example", "test_gsk_example", " test_sk_example", "", "   "})
  @NullSource
  void testOrUnconfiguredKeyCanChargeRegardlessOfSwitch(String key) {
    assertThat(guard(false, key).canCharge()).isTrue();
    assertThat(guard(true, key).canCharge()).isTrue();
    guard(false, key).requireChargeAllowed();
  }

  @Test
  void scheduledRunIsNotBlockedWhenChargingAllowed() {
    assertThat(guard(false, "test_sk_example").isBlockedForScheduledRun("billing-renewal"))
        .isFalse();
    assertThat(
            new LiveChargingGuard(properties(true), "", "live_sk_example", CLOCK, true, List.of())
                .isBlockedForScheduledRun("billing-renewal"))
        .isFalse();
  }

  @Test
  void liveScheduledRunsStayClosedWhileOnlyTestOfficesAreOpenButDirectChargeIsAllowed() {
    LiveChargingGuard isolated =
        new LiveChargingGuard(properties(true), "", "live_sk_example", CLOCK, false, List.of(4L));

    assertThat(isolated.canRunScheduledCharges()).isFalse();
    assertThat(isolated.isBlockedForScheduledRun("billing-first-charge")).isTrue();
    assertThat(isolated.isBlockedForScheduledRun("billing-renewal")).isTrue();
    assertThat(isolated.isBlockedForScheduledRun("billing-retry")).isTrue();
    isolated.requireChargeAllowed(4L);
    assertThat(guard(true, "live_sk_example").isBlockedForScheduledRun("billing-renewal")).isTrue();
  }

  @Test
  void separateLiveCredentialRequiresExplicitLaunchSwitchEvenWithTestKey() {
    LiveChargingGuard blocked =
        new LiveChargingGuard(properties(false), "test_sk_example", "live_sk_example", CLOCK);

    assertThat(blocked.canCharge()).isFalse();
    assertThat(blocked.isBlockedForScheduledRun("billing-renewal")).isTrue();
    assertThat(
            new LiveChargingGuard(properties(true), "test_sk_example", "live_sk_example", CLOCK)
                .canCharge())
        .isTrue();
    assertThat(new LiveChargingGuard(properties(false), "test_sk_example", "  ", CLOCK).canCharge())
        .isTrue();
  }

  @Test
  void blockedCardIssuersMatchCodeOrNameIgnoringCaseAndBlanks() {
    BillingProperties props =
        new BillingProperties(
            1000,
            Duration.ofMinutes(15),
            false,
            "",
            "",
            java.util.Arrays.asList(" 51 ", "삼성", "", null, "Samsung", "51"));

    assertThat(props.blockedCardIssuers()).containsExactly("51", "삼성", "SAMSUNG");
    assertThat(props.isCardIssuerBlocked("51")).isTrue();
    assertThat(props.isCardIssuerBlocked(" samsung ")).isTrue();
    assertThat(props.isCardIssuerBlocked("삼성")).isTrue();
    assertThat(props.isCardIssuerBlocked("41")).isFalse();
    assertThat(props.isCardIssuerBlocked("")).isFalse();
    assertThat(props.isCardIssuerBlocked(null)).isFalse();
    assertThat(
            new BillingProperties(1000, Duration.ofMinutes(15), false, "", "", null)
                .isCardIssuerBlocked("51"))
        .isFalse();
  }

  @Test
  void scheduledRunIsBlockedWhenLiveKeyWithoutSwitch() {
    assertThat(guard(false, "live_sk_example").isBlockedForScheduledRun("billing-renewal"))
        .isTrue();
  }

  @Test
  void isolatedLiveTrialAdmitsOnlyTheConfiguredOffice() {
    LiveChargingGuard guard =
        new LiveChargingGuard(
            properties(true), "test_sk_example", "live_sk_example", CLOCK, false, List.of(4L));

    guard.requireChargeAllowed(4L);
    assertThatThrownBy(() -> guard.requireChargeAllowed(5L))
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.FEATURE_NOT_OPEN);
    assertThat(guard.officeAllowed(null)).isFalse();
    assertThat(guard(true, "live_sk_example").officeAllowed(4L)).isFalse();
    assertThat(
            new LiveChargingGuard(properties(true), "", "live_sk_example", CLOCK, true, List.of())
                .officeAllowed(5L))
        .isTrue();
  }
}
