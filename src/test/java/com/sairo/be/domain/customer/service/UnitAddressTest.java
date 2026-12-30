package com.sairo.be.domain.customer.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class UnitAddressTest {

  @ParameterizedTest
  @CsvSource({
    "101동 1203호,101,1203,",
    "제101동 제1203호,101,1203,",
    "행복아파트101동1203호,101,1203,",
    "0101동 0203호,101,203,",
    "101-1203,101,1203,",
    "101-1203호,101,1203,",
    "가동 201호,가,201,",
    "a동 b101호,A,B101,",
    "201-1호,,201-1,",
    "3층 301호,,301,3",
    "지하 1층 101호,,101,-1",
    "B1층,,,-1",
    "1203,,1203,",
    "(합정동) 302호,,302,",
    "합정동 302호,,302,",
    "상가,,,",
    "'',,,"
  })
  void 상세주소에서_동과_호와_층을_읽고_모르면_비운다(String detail, String dong, String ho, Integer floor) {
    assertThat(UnitAddress.parse(detail)).isEqualTo(new UnitAddress(dong, ho, floor));
  }

  @Test
  void 동과_호를_번호순으로_놓고_모르는_값은_뒤로_보낸다() {
    var sorted =
        Stream.of("상가", "가동 1호", "102동 9호", "101동 1203호", "101동 203호", "101동 B1호", "7호")
            .map(UnitAddress::parse)
            .sorted(UnitAddress.ORDER)
            .toList();
    assertThat(sorted)
        .isEqualTo(
            Stream.of("101동 B1호", "101동 203호", "101동 1203호", "102동 9호", "가동 1호", "7호", "상가")
                .map(UnitAddress::parse)
                .toList());
    assertThat(UnitAddress.dongOf(" 101동 ")).isEqualTo("101");
    assertThat(UnitAddress.dongOf("")).isNull();
    assertThat(List.of("101", "102", "가")).isSortedAccordingTo(UnitAddress::compareDong);
  }
}
