package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class RepeatedFailuresTest {

  private static final Instant NOW = Instant.parse("2026-12-30T00:00:00Z");

  private final RepeatedFailures failures = new RepeatedFailures();

  @Test
  void 같은_오류는_처음과_원인이_바뀔_때와_하루_뒤에만_전체를_남긴다() {
    assertThat(failures.needsTrace("stale:1", sql("23514"), NOW)).isTrue();
    assertThat(failures.needsTrace("stale:1", sql("23514"), NOW.plusSeconds(300))).isFalse();
    assertThat(failures.needsTrace("stale:2", sql("23514"), NOW.plusSeconds(300))).isTrue();
    assertThat(failures.needsTrace("stale:1", sql("57014"), NOW.plusSeconds(600))).isTrue();
    Instant nextDay = NOW.plusSeconds(600).plus(Duration.ofDays(1));
    assertThat(failures.needsTrace("stale:1", sql("57014"), nextDay.minusSeconds(1))).isFalse();
    assertThat(failures.needsTrace("stale:1", sql("57014"), nextDay)).isTrue();
  }

  @Test
  void 정리된_뒤_다시_나면_처음처럼_전체를_남긴다() {
    assertThat(failures.needsTrace("stale:1", sql("23514"), NOW)).isTrue();
    failures.clear("stale:1");
    assertThat(failures.needsTrace("stale:1", sql("23514"), NOW)).isTrue();
  }

  private static RuntimeException sql(String state) {
    return new IllegalStateException(new SQLException("시험 오류", state));
  }
}
