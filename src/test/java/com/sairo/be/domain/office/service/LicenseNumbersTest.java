package com.sairo.be.domain.office.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class LicenseNumbersTest {

  @Test
  void 비교에서_빼는_문자는_표기를_통일할_때_지우는_문자와_공백_전부다() {
    Pattern removedOrSpace = Pattern.compile("[\\p{Cc}\\p{Cf}\\s\\p{Z}]");
    Pattern ignored = Pattern.compile(LicenseNumbers.IGNORED);

    List<String> different =
        IntStream.rangeClosed(1, Character.MAX_CODE_POINT)
            .filter(codePoint -> codePoint < 0xD800 || codePoint > 0xDFFF)
            .mapToObj(Character::toString)
            .filter(
                text -> removedOrSpace.matcher(text).matches() != ignored.matcher(text).matches())
            .map(text -> Integer.toHexString(text.codePointAt(0)))
            .toList();

    assertThat(different).isEmpty();
  }
}
