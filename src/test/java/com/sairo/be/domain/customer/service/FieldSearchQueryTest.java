package com.sairo.be.domain.customer.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class FieldSearchQueryTest {

  @ParameterizedTest
  @CsvSource({
    "101동 1203호,'',101,1203,true",
    "101동1203호,'',101,1203,true",
    "101-1203,'',101,1203,true",
    "행복빌라 201호,행복빌라,,201,true",
    "행복빌라201호,행복빌라,,201,true",
    "행복아파트101동203호,행복아파트,101,203,true",
    "합정 행복 제101동,합정|행복,101,,true",
    "합정동 12,합정동,,12,false",
    "제012동 01호,'',12,1,true",
    "00호,'',,0,true"
  })
  void 끝에_붙은_동과_호를_갈라_읽는다(String text, String words, String dong, String ho, boolean explicit) {
    var query = FieldSearchQuery.parse(text);
    assertThat(String.join("|", query.words())).isEqualTo(words);
    assertThat(query.unit()).isEqualTo(new FieldSearchQuery.Unit(dong, ho, explicit));
  }

  @Test
  void 전화번호와_이름을_구분한다() {
    assertThat(FieldSearchQuery.parse("5678").lastDigitsOnly()).isTrue();
    assertThat(FieldSearchQuery.parse("010-1234-5678").digits()).isEqualTo("01012345678");
    assertThat(FieldSearchQuery.parse("010-1234-5678").partialPhone()).isTrue();
    assertThat(FieldSearchQuery.parse("010 1234 5678").needsWordSearch()).isFalse();
    assertThat(FieldSearchQuery.parse(" 김하늘  5678 ").nameAndLastDigits())
        .isEqualTo(new FieldSearchQuery.NameAndDigits("김하늘", "5678"));
    assertThat(FieldSearchQuery.parse("김하늘\u0000").text()).isEqualTo("김하늘");
    assertThat(FieldSearchQuery.parse("김하늘").unit()).isNull();
    assertThat(FieldSearchQuery.parse("합정동").words()).isEqualTo(List.of("합정동"));
    assertThat(FieldSearchQuery.parse("행복빌라 201호").searchesPeopleByText()).isFalse();
  }

  @ParameterizedTest
  @CsvSource({"1호,true", "2동,true", "2동 1호,true", "1203,true", "12,true", "05,true"})
  void 동이나_호라고_적은_말은_짧아도_상세주소에서_찾는다(String text, boolean searched) {
    assertThat(FieldSearchQuery.parse(text).needsWordSearch()).isEqualTo(searched);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "김", "김 ", " 1"})
  void 공백을_뺀_두_글자보다_짧으면_거절한다(String text) {
    assertThatThrownBy(() -> FieldSearchQuery.parse(text)).isInstanceOf(BusinessException.class);
  }

  @Test
  void 쉰_글자를_넘으면_거절한다() {
    assertThat(FieldSearchQuery.parse("가".repeat(50)).text()).hasSize(50);
    assertThatThrownBy(() -> FieldSearchQuery.parse("가".repeat(51)))
        .isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> FieldSearchQuery.parse(null)).isInstanceOf(BusinessException.class);
  }
}
