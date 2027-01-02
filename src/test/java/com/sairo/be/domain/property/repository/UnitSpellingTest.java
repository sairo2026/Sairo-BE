package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.regex.Pattern;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class UnitSpellingTest {

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          304            |     | 304 | true
          304호          |     | 304 | true
          304 호         |     | 304 | true
          0304호실       |     | 304 | true
          101동304호     |     | 304 | true
          304 주인 거주  |     | 304 | true
          304,305호      |     | 304 | true
          304(복층)      |     | 304 | true
          (304)          |     | 304 | true
          304/305        |     | 304 | true
          101-304        |     | 304 | true
          3040호         |     | 304 | false
          1304호         |     | 304 | false
          304동          |     | 304 | false
          가온아파트 2단지  |  | 2   | false
          가온아파트 2 단지 |  | 2   | false
          가온타워 2 101동  |  | 2   | false
          래미안 2차     |     | 2   | false
          59평           |     | 59  | false
          1층            |     | 1   | false
          1 층           |     | 1   | false
          2가            |     | 2   | false
          304 단지         |     | 304 | false
          304 차          |     | 304 | false
          304 평          |     | 304 | false
          304 평형         |     | 304 | false
          304 층          |     | 304 | false
          304 동          |     | 304 | false
          304 블록         |     | 304 | false
          304 블럭         |     | 304 | false
          304 세대         |     | 304 | false
          304 가구         |     | 304 | false
          304 관          |     | 304 | false
          304 개          |     | 304 | false
          304 년          |     | 304 | false
          304 월          |     | 304 | false
          304 일          |     | 304 | false
          304 만          |     | 304 | false
          304 억          |     | 304 | false
          304 ㎡          |     | 304 | false
          304 m2         |     | 304 | false
          2 블록         |     | 2   | false
          59㎡           |     | 59  | false
          59m2           |     | 59  | false
          2블록          |     | 2   | false
          304 평, 남향   |     | 304 | false
          304 평일 방문 가능   |  | 304 | true
          304 차량 주차 가능   |  | 304 | true
          304 일반 문의        |  | 304 | true
          101-304 평일 방문 가능 | 101 | 304 | true
          101동 304 평   | 101 | 304 | false
          래미안 3동     | 3   |     | true
          래미안 3 동    | 3   |     | true
          3-201          | 3   |     | true
          래미안 3차     | 3   |     | false
          래미안 3단지   | 3   |     | false
          3층            | 3   |     | false
          13동           | 3   |     | false
          101동304호     | 101 | 304 | true
          101 동 304 호  | 101 | 304 | true
          101-304        | 101 | 304 | true
          101동 304      | 101 | 304 | true
          101동 3층 304호 | 101 | 304 | true
          101동 304평    | 101 | 304 | false
          1101동 304호   | 101 | 304 | false
          101차 304호    | 101 | 304 | false
          """)
  void 숫자_뒤에_다른_단위가_오면_동이나_호로_보지_않는다(String text, String dong, String ho, boolean matched) {
    assertThat(Pattern.compile(UnitSpelling.pattern(dong, ho)).matcher(text).find())
        .isEqualTo(matched);
  }
}
