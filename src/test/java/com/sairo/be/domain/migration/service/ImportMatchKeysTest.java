package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import org.junit.jupiter.api.Test;

class ImportMatchKeysTest {

  private static final String LETTERS = " \t\n\u000B\f\r\u0085\u00A0\u3000-0189가나AZİ";

  @Test
  void 공백_제거와_숫자_추출은_모든_문자에서_정규식_결과와_같다() {
    for (int code = 0; code <= Character.MAX_VALUE; code++) {
      if (Character.isSurrogate((char) code)) {
        continue;
      }
      String text = "Ab" + (char) code + " 1" + (char) code;
      assertSameAsPattern(text);
    }
    Random random = new Random(20261229L);
    for (int round = 0; round < 5_000; round++) {
      StringBuilder text = new StringBuilder();
      for (int i = random.nextInt(12); i > 0; i--) {
        text.append(LETTERS.charAt(random.nextInt(LETTERS.length())));
      }
      assertSameAsPattern(text.toString());
    }
  }

  @Test
  void 값이_없으면_빈_문자열이다() {
    assertThat(ImportMatchKeys.compact(null)).isEmpty();
    assertThat(ImportMatchKeys.digits(null)).isEmpty();
  }

  private static void assertSameAsPattern(String text) {
    assertThat(ImportMatchKeys.compact(text)).isEqualTo(text.replaceAll("\\s+", "").toLowerCase());
    assertThat(ImportMatchKeys.digits(text)).isEqualTo(text.replaceAll("\\D", ""));
  }
}
