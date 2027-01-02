package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.support.TimeRules;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ExportFrequencyTest {

  private static final Instant NEW_YEAR_EVE = Instant.parse("2026-12-31T14:59:59Z");

  private static ZonedDateTime next(ExportFrequency frequency, long office, Instant after) {
    return TimeRules.toDisplay(frequency.next(office, after));
  }

  @Test
  void 매달_또는_분기_첫날_새벽에_시작하고_시작한_뒤에는_다음_회차다() {
    ZonedDateTime month = next(ExportFrequency.MONTHLY, 7, NEW_YEAR_EVE);
    assertThat(month.toLocalDate()).hasToString("2027-01-01");
    assertThat(next(ExportFrequency.MONTHLY, 7, month.toInstant()).toLocalDate())
        .hasToString("2027-02-01");
    assertThat(next(ExportFrequency.QUARTERLY, 7, month.toInstant()).toLocalDate())
        .hasToString("2027-04-01");
    assertThat(next(ExportFrequency.QUARTERLY, 7, month.toInstant().minusSeconds(1)))
        .isEqualTo(month);
  }

  @Test
  void 사무소마다_한_시부터_여섯_시_사이로_나눈다() {
    Set<Integer> minutes = new HashSet<>();
    for (long office = 1; office <= 300; office++) {
      ZonedDateTime slot = next(ExportFrequency.MONTHLY, office, NEW_YEAR_EVE);
      assertThat(slot.getHour()).isBetween(1, 5);
      minutes.add(slot.getHour() * 60 + slot.getMinute());
    }
    assertThat(minutes).hasSize(300);
  }
}
