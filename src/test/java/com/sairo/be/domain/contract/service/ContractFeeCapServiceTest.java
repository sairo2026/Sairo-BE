package com.sairo.be.domain.contract.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.contract.entity.ContractValues;
import com.sairo.be.domain.contract.entity.DealType;
import com.sairo.be.domain.contract.service.ContractFeeCapService.AssetKind;
import com.sairo.be.global.error.BusinessException;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ContractFeeCapServiceTest {
  private static final LocalDate CURRENT = LocalDate.of(2026, 12, 12);
  private static final String SEOUL = "서울특별시 중구 테스트로 1";
  private static final String GYEONGGI = "경기도 고양시 테스트로 1";

  @ParameterizedTest
  @CsvSource({
    "SALE, 49999999, 6, 250000",
    "SALE, 50000000, 5, 250000",
    "SALE, 199999999, 5, 800000",
    "SALE, 200000000, 4, 800000",
    "SALE, 900000000, 5, 4500000",
    "SALE, 1200000000, 6, 7200000",
    "SALE, 1500000000, 7, 10500000",
    "JEONSE, 49999999, 5, 200000",
    "JEONSE, 50000000, 4, 200000",
    "JEONSE, 99999999, 4, 300000",
    "JEONSE, 100000000, 3, 300000",
    "JEONSE, 600000000, 4, 2400000",
    "JEONSE, 1200000000, 5, 6000000",
    "JEONSE, 1500000000, 6, 9000000"
  })
  void 주택_거래금액_경계에_요율과_고정_한도를_적용한다(DealType deal, long amount, int rate, long won) {
    var cap =
        ContractFeeCapService.calculate(
            values(deal, amount, amount, null), SEOUL, CURRENT, AssetKind.HOUSING);
    assertThat(cap.maximumRatePermille()).isEqualTo(rate);
    assertThat(cap.statutoryCapExcludingVatWon()).isEqualTo(won);
  }

  @Test
  void 월세_환산의_5천만원_경계는_미만일_때만_70배를_쓴다() {
    var below =
        ContractFeeCapService.calculate(
            values(DealType.MONTHLY, null, 19_999_999L, 300_000L),
            SEOUL,
            CURRENT,
            AssetKind.HOUSING);
    var at =
        ContractFeeCapService.calculate(
            values(DealType.MONTHLY, null, 20_000_000L, 300_000L),
            SEOUL,
            CURRENT,
            AssetKind.HOUSING);
    assertThat(below.transactionValueWon()).isEqualTo(40_999_999L);
    assertThat(at.transactionValueWon()).isEqualTo(50_000_000L);
  }

  @Test
  void 오피스텔과_그_외_물건의_전국_상한을_구분한다() {
    var sale = values(DealType.SALE, 140_000_000L, null, null);
    var rent = values(DealType.JEONSE, null, 140_000_000L, null);
    assertThat(
            ContractFeeCapService.calculate(sale, null, CURRENT, AssetKind.QUALIFIED_OFFICETEL)
                .statutoryCapExcludingVatWon())
        .isEqualTo(700_000L);
    assertThat(
            ContractFeeCapService.calculate(rent, null, CURRENT, AssetKind.QUALIFIED_OFFICETEL)
                .statutoryCapExcludingVatWon())
        .isEqualTo(560_000L);
    assertThat(
            ContractFeeCapService.calculate(rent, null, CURRENT, AssetKind.OTHER)
                .statutoryCapExcludingVatWon())
        .isEqualTo(1_260_000L);
  }

  @Test
  void 확인된_지역과_시행일만_사용한다() {
    var sale = values(DealType.SALE, 140_000_000L, null, null);
    var cap =
        ContractFeeCapService.calculate(
            sale, GYEONGGI, LocalDate.of(2022, 3, 4), AssetKind.HOUSING);
    assertThat(cap.jurisdiction()).isEqualTo("GYEONGGI");
    assertThat(cap.effectiveSince()).isEqualTo(LocalDate.of(2022, 3, 4));
    assertThatThrownBy(
            () ->
                ContractFeeCapService.calculate(
                    sale, GYEONGGI, LocalDate.of(2022, 3, 3), AssetKind.HOUSING))
        .isInstanceOf(BusinessException.class);
    assertThatThrownBy(
            () -> ContractFeeCapService.calculate(sale, "그 외 지역", CURRENT, AssetKind.HOUSING))
        .isInstanceOf(BusinessException.class);
  }

  @Test
  void 월세_환산에서_정수_범위를_넘으면_금액을_출력하지_않는다() {
    var rent = values(DealType.MONTHLY, null, 0L, Long.MAX_VALUE);
    assertThatThrownBy(
            () -> ContractFeeCapService.calculate(rent, SEOUL, CURRENT, AssetKind.HOUSING))
        .isInstanceOf(BusinessException.class);
  }

  @ParameterizedTest
  @CsvSource({
    "부산광역시 중구 테스트로 1, BUSAN, 2022-02-16",
    "인천광역시 중구 테스트로 1, INCHEON, 2022-04-21",
    "세종특별자치시 테스트로 1, SEJONG, 2023-04-17",
    "대전광역시 동구 테스트로 1, DAEJEON, 2024-05-17",
    "울산광역시 남구 테스트로 1, ULSAN, 2025-07-03"
  })
  void 지자체별_확인된_시행일과_요율을_적용한다(String officeAddress, String region, LocalDate effectiveSince) {
    var sale = values(DealType.SALE, 450_000_000L, null, null);
    var result =
        ContractFeeCapService.calculate(sale, officeAddress, effectiveSince, AssetKind.HOUSING);
    assertThat(result.jurisdiction()).isEqualTo(region);
    assertThat(result.effectiveSince()).isEqualTo(effectiveSince);
    assertThat(result.statutoryCapExcludingVatWon()).isEqualTo(1_800_000L);
    assertThatThrownBy(
            () ->
                ContractFeeCapService.calculate(
                    sale, officeAddress, effectiveSince.minusDays(1), AssetKind.HOUSING))
        .isInstanceOf(BusinessException.class);
  }

  private static ContractValues values(DealType deal, Long sale, Long deposit, Long rent) {
    return new ContractValues(deal, null, null, sale, deposit, rent, null, null, null, null, null);
  }
}
