package com.sairo.be.domain.customer.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class DemandMatchRulesTest {

  private static boolean matches(String address, String region) {
    String words = DemandMatchRules.addressWords(address);
    return DemandMatchRules.regionWords(List.of(region)).getFirst().stream()
        .allMatch(word -> words.contains(" " + word.word()));
  }

  @Test
  void 지역은_시도_줄임말과_낱말_앞부분으로_비교하고_낱말_가운데는_맞추지_않는다() {
    String mapo = "서울특별시 마포구 양화로 1 (합정동, 행복빌라)";
    assertThat(matches(mapo, "서울 마포구")).isTrue();
    assertThat(matches(mapo, "서울시")).isTrue();
    assertThat(matches(mapo, "마포")).isTrue();
    assertThat(matches(mapo, "합정동")).isTrue();
    assertThat(matches(mapo, "부산 마포구")).isFalse();
    assertThat(matches("서울 성동구 왕십리로 1", "동구")).isFalse();
    assertThat(matches("경기 성남시 분당구 1", "경기도 분당")).isTrue();
    assertThat(matches("경기도 광주시 1", "광주광역시")).isFalse();
  }

  @Test
  void 주소가_비어_있으면_낱말도_비운다() {
    assertThat(DemandMatchRules.addressWords(null)).isEmpty();
    assertThat(DemandMatchRules.addressWords("  ")).isEmpty();
    assertThat(DemandMatchRules.regionWords(List.of("  "))).isEmpty();
  }
}
