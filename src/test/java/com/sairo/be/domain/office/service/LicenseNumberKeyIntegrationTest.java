package com.sairo.be.domain.office.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

@IntegrationTest
class LicenseNumberKeyIntegrationTest {

  @Autowired private JdbcTemplate jdbcTemplate;

  @Test
  void DB의_비교값은_Java의_비교값과_같다() {
    Pattern unusual = Pattern.compile("[\\p{Cc}\\p{Cf}\\s\\p{Z}\\p{Pd}\\p{Sm}]");
    List<String> values = new ArrayList<>();
    IntStream.rangeClosed(1, Character.MAX_CODE_POINT)
        .filter(codePoint -> codePoint < 0xD800 || codePoint > 0xDFFF)
        .mapToObj(Character::toString)
        .filter(text -> unusual.matcher(text).matches())
        .forEach(text -> values.add("제11110" + text + "2026-00001 호"));
    LicenseNumbers.DASHES.chars().forEach(dash -> values.add("11110 " + (char) dash + " 2026"));
    values.add("１１１１０－２０２６－００００１");

    List<String> keys =
        jdbcTemplate.queryForList(
            "SELECT office_license_key(v) FROM unnest(?::text[]) WITH ORDINALITY AS t(v, n) ORDER"
                + " BY n",
            String.class,
            (Object) values.toArray(String[]::new));

    assertThat(keys)
        .containsExactlyElementsOf(
            values.stream()
                .map(value -> LicenseNumbers.comparisonKey(LicenseNumbers.normalize(value)))
                .toList());
  }
}
