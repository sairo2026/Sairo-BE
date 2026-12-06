package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.port.PgEnvironment;
import com.sairo.be.global.port.PgProvenance;
import org.junit.jupiter.api.Test;

class FlatRatePaidConversionCardPolicyTest {

  private static final PgProvenance TEST_CARD =
      PgProvenance.of(PgEnvironment.TEST, null, "test-credential");
  private static final PgProvenance LIVE_CARD =
      PgProvenance.of(PgEnvironment.LIVE, "live-merchant", "live-credential");

  @Test
  void productionAcceptsOnlyALiveCard() {
    assertThat(FlatRatePaidConversionService.cardAccepted(LIVE_CARD, true)).isTrue();
    assertThat(FlatRatePaidConversionService.cardAccepted(TEST_CARD, true)).isFalse();
    assertThat(FlatRatePaidConversionService.cardAccepted(PgProvenance.UNKNOWN, true)).isFalse();
  }

  @Test
  void nonProductionKeepsTestCardsUsableButNeverAnUnknownOne() {
    assertThat(FlatRatePaidConversionService.cardAccepted(TEST_CARD, false)).isTrue();
    assertThat(FlatRatePaidConversionService.cardAccepted(LIVE_CARD, false)).isTrue();
    assertThat(FlatRatePaidConversionService.cardAccepted(PgProvenance.UNKNOWN, false)).isFalse();
  }
}
