package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ContactMaskingTest {

  @Test
  void 이름은_첫_글자만_남기고_가린다() {
    assertThat(ContactMasking.personName("홍길동")).isEqualTo("홍**");
    assertThat(ContactMasking.personName("남궁민")).isEqualTo("남**");
    assertThat(ContactMasking.personName("김수")).isEqualTo("김*");
  }

  @Test
  void 한_글자_이름은_모두_가린다() {
    assertThat(ContactMasking.personName("김")).isEqualTo("*");
  }

  @Test
  void 보충_문자로_된_첫_글자도_깨지지_않는다() {
    assertThat(ContactMasking.personName("\uD842\uDFB7야마")).isEqualTo("\uD842\uDFB7**");
  }

  @Test
  void 빈_이름과_널은_그대로_돌려준다() {
    assertThat(ContactMasking.personName("")).isEmpty();
    assertThat(ContactMasking.personName(null)).isNull();
  }
}
