package com.sairo.be.domain.ops.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.ops.repository.OperatorTrustedDeviceRepository.Device;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class OperatorTrustedDeviceExpiryTest {
  private final Instant issued = Instant.parse("2026-12-05T12:00:00Z");
  private final UUID id = UUID.randomUUID();

  @Test
  void inactivityEndsAtExactThirtyDayBoundary() {
    Device device = device(issued, null);
    Instant limit = issued.plus(30, ChronoUnit.DAYS);
    assertValidAt(device, limit.minusMillis(1), true);
    assertValidAt(device, limit, false);
  }

  @Test
  void activityExtendsIdleWindowButNeverMovesNinetyDayLimit() {
    Device device = device(issued.plus(89, ChronoUnit.DAYS), null);
    Instant limit = issued.plus(90, ChronoUnit.DAYS);
    assertValidAt(device, limit.minusMillis(1), true);
    assertValidAt(device, limit, false);
  }

  @Test
  void revokedDeviceCannotRestoreEvenBeforeBothLimits() {
    Device device = device(issued, issued.plusSeconds(1));
    assertValidAt(device, issued.plusSeconds(2), false);
  }

  private Device device(Instant lastActive, Instant revoked) {
    return new Device(
        id,
        1,
        "Desk",
        "test-browser",
        issued,
        lastActive,
        issued.plus(90, ChronoUnit.DAYS),
        revoked);
  }

  private void assertValidAt(Device device, Instant now, boolean expected) {
    assertThat(
            OperatorTrustedDeviceService.valid(device, Clock.fixed(now, ZoneOffset.UTC).instant()))
        .isEqualTo(expected);
  }
}
