package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AmountBreakdownTest {

  @ParameterizedTest
  @CsvSource({
    "39000, 35455, 3545",
    "59000, 53636, 5364",
    "79000, 71818, 7182",
    "19500, 17727, 1773",
    "29500, 26818, 2682",
    "39500, 35909, 3591"
  })
  void 정액_요금과_첫_결제_금액은_반올림한_부가세로_나누고_합계가_맞는다(long total, long supply, long vat) {
    AmountBreakdown breakdown = AmountBreakdown.flatRate(total, 1000);

    assertThat(breakdown.totalAmount()).isEqualTo(total);
    assertThat(breakdown.supplyAmount()).isEqualTo(supply);
    assertThat(breakdown.vatAmount()).isEqualTo(vat);
    assertThat(breakdown.supplyAmount() + breakdown.vatAmount()).isEqualTo(total);
    assertThat(breakdown.vatAmount())
        .isEqualTo(LaunchPaidPromotionSchedule.vatIncluded(total, 1000));
  }

  @ParameterizedTest
  @CsvSource({
    "39000, 35455, 3545",
    "59000, 53637, 5363",
    "79000, 71819, 7181",
    "19500, 17728, 1772",
    "29500, 26819, 2681",
    "39500, 35910, 3590"
  })
  void 구형_인원_요금은_청구서와_같은_내림_부가세로_나누고_합계가_맞는다(long total, long supply, long vat) {
    AmountBreakdown breakdown = AmountBreakdown.legacy(total, 1000);

    assertThat(breakdown.totalAmount()).isEqualTo(total);
    assertThat(breakdown.supplyAmount()).isEqualTo(supply);
    assertThat(breakdown.vatAmount()).isEqualTo(vat);
    assertThat(breakdown.supplyAmount() + breakdown.vatAmount()).isEqualTo(total);
    assertThat(breakdown.vatAmount()).isEqualTo(VatCalculator.vatAmount(total, 1000));
  }

  @Test
  void 저장된_부가세가_있으면_그_값을_그대로_쓰고_없으면_null이다() {
    AmountBreakdown stored = AmountBreakdown.ofStoredVat(59000, 5364);
    assertThat(stored.supplyAmount()).isEqualTo(53636);
    assertThat(stored.vatAmount()).isEqualTo(5364);
    assertThat(stored.totalAmount()).isEqualTo(59000);

    assertThat(AmountBreakdown.ofNullableStoredVat(59000L, null)).isNull();
    assertThat(AmountBreakdown.ofNullableStoredVat(null, 5364L)).isNull();
    assertThat(AmountBreakdown.ofNullableStoredVat(59000L, 5363L))
        .isEqualTo(new AmountBreakdown(53637, 5363, 59000));
  }

  @Test
  void 첫_결제_절반_금액에서_분해한_합계가_첫_결제액과_같다() {
    for (long monthly : new long[] {39000, 59000, 79000}) {
      long first = LaunchPaidPromotionSchedule.firstPaymentAmount(monthly, 50);
      AmountBreakdown breakdown = AmountBreakdown.flatRate(first, 1000);

      assertThat(breakdown.totalAmount()).isEqualTo(first);
      assertThat(breakdown.supplyAmount() + breakdown.vatAmount()).isEqualTo(first);
    }
  }
}
