package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class KoreanParticlesTest {

  @ParameterizedTest
  @CsvSource({
    "대표, 대표로",
    "공인중개사, 공인중개사로",
    "중개보조원, 중개보조원으로",
    "서울, 서울로",
    "사무실, 사무실로",
    "부산역, 부산역으로",
    "집, 집으로"
  })
  void 끝_글자_받침이_없거나_리을이면_로_그_밖의_받침이면_으로를_붙인다(String word, String expected) {
    assertThat(KoreanParticles.withEuro(word)).isEqualTo(expected);
  }

  @ParameterizedTest
  @CsvSource({"ABC, ABC(으)로", "'', (으)로"})
  void 한글_음절로_끝나지_않으면_두_형태를_함께_쓴다(String word, String expected) {
    assertThat(KoreanParticles.withEuro(word)).isEqualTo(expected);
  }
}
