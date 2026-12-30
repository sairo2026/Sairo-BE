package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import java.util.regex.Pattern;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class UnitSpellingDatabaseIntegrationTest extends PropertyIntegrationTestBase {

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          304 블록       |     | 304 | false
          304 블록A      |     | 304 | true
          304 블록a      |     | 304 | true
          304 블록 A     |     | 304 | false
          304 평B타입    |     | 304 | true
          304 M2         |     | 304 | false
          304 m2         |     | 304 | false
          304 M2A        |     | 304 | true
          59M2           |     | 59  | false
          304 평일       |     | 304 | true
          304 Type       |     | 304 | true
          A304호         |     | 304 | true
          304A           |     | 304 | false
          304a           |     | 304 | false
          101동 304 블록A | 101 | 304 | true
          101동 304 M2   | 101 | 304 | false
          B101-304 평일  | 101 | 304 | true
          """)
  void 대소문자가_섞여도_자바와_데이터베이스가_같게_판정한다(String text, String dong, String ho, boolean matched) {
    String pattern = UnitSpelling.pattern(dong, ho);
    boolean found =
        JdbcClient.create(jdbcTemplate)
            .sql("SELECT " + UnitSpelling.matches("CAST(:text AS text)"))
            .param("text", text)
            .param("unitPattern", pattern)
            .query(Boolean.class)
            .single();

    assertThat(Pattern.compile(pattern).matcher(text).find()).isEqualTo(matched);
    assertThat(found).isEqualTo(matched);
  }
}
