package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class ImportSensitiveColumnsTest {

  @Test
  void 숫자가_적어도_짧은_비밀과_은행명_아래_아홉자리_계좌를_가린다() {
    for (String value : List.of("비번: F", "현관 ####", "우리 123456789", "안내\n비번: F")) {
      assertThat(ImportSensitiveColumns.cellHoldsSecret("메모", value, value)).isTrue();
    }
    assertThat(ImportSensitiveColumns.headerHoldsCode("비밀번호", "x")).isTrue();
    assertThat(ImportSensitiveColumns.looksSensitiveText("메모", "주민등록번호: 값")).isTrue();
  }

  @Test
  void 숫자_최소_길이와_전화번호_접수번호_예외를_지킨다() {
    assertThat(ImportSensitiveColumns.looksSensitive(null, "123456789")).isFalse();
    assertThat(ImportSensitiveColumns.looksSensitive(null, "1234567890")).isTrue();
    assertThat(ImportSensitiveColumns.looksSensitive(null, "123-456-7890")).isTrue();
    assertThat(ImportSensitiveColumns.looksSensitive("접수번호", "1234567890")).isFalse();
    assertThat(ImportSensitiveColumns.looksSensitive(null, "000-5000-0001")).isFalse();
    assertThat(ImportSensitiveColumns.looksLikeIdentityNumber("9001011234567")).isTrue();
    assertThat(ImportSensitiveColumns.looksLikeIdentityNumber("900101.1234567")).isTrue();
  }

  @Test
  void 점과_공백으로_나뉜_숫자와_문장_속_숫자도_검사한다() {
    for (String value : List.of("1234.5678.9012", "번호 1234 5678 9012", "1234\t5678\t9012")) {
      assertThat(ImportSensitiveColumns.looksSensitive(null, value)).isTrue();
    }
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("id", "1234\t5678\t9012")).isTrue();
    assertThat(ImportSensitiveColumns.holdsCardNumber("4111 1111-1111 1111")).isTrue();
  }
}
