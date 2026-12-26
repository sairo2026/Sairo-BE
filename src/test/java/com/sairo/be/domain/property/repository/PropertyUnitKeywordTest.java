package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PropertyUnitKeywordTest {

  @Test
  void 동_호_층_조각이_있는_키워드만_공백을_뺀_소문자_키를_만든다() {
    assertThat(PropertyReadRepository.unitKey("101동 1203호")).isEqualTo("101동1203호");
    assertThat(PropertyReadRepository.unitKey("101동")).isEqualTo("101동");
    assertThat(PropertyReadRepository.unitKey("1203 호")).isEqualTo("1203호");
    assertThat(PropertyReadRepository.unitKey("12층")).isEqualTo("12층");
    assertThat(PropertyReadRepository.unitKey("  래미안 101동  ")).isEqualTo("래미안101동");
    assertThat(PropertyReadRepository.unitKey("B동 1203호")).isEqualTo("b동1203호");
  }

  @Test
  void 조각이_없거나_세_글자_미만이면_상세_주소를_보지_않는다() {
    assertThat(PropertyReadRepository.unitKey(null)).isNull();
    assertThat(PropertyReadRepository.unitKey("래미안")).isNull();
    assertThat(PropertyReadRepository.unitKey("역삼동")).isNull();
    assertThat(PropertyReadRepository.unitKey("101")).isNull();
    assertThat(PropertyReadRepository.unitKey("3층")).isNull();
    assertThat(PropertyReadRepository.unitKey("5호")).isNull();
    assertThat(PropertyReadRepository.unitKey("동 호")).isNull();
  }

  @Test
  void 상세_주소를_보지_않는_키워드의_조건식은_기존과_글자까지_같다() {
    assertThat(
            PropertyReadRepository.propertyFieldKeywordMatches(
                "lower(p.name)", "lower(coalesce(p.address, ''))", false))
        .isEqualTo(
            "(lower(p.name) LIKE :keyword ESCAPE '\\' OR lower(coalesce(p.address, '')) LIKE"
                + " :keyword ESCAPE '\\')");
  }

  @Test
  void 상세_주소를_보는_조건식은_색인_식과_같은_식으로_상세_주소만_더한다() {
    assertThat(
            PropertyReadRepository.propertyFieldKeywordMatches(
                "lower(p.name)", "lower(coalesce(p.address, ''))", true))
        .isEqualTo(
            "(lower(p.name) LIKE :keyword ESCAPE '\\' OR lower(coalesce(p.address, '')) LIKE"
                + " :keyword ESCAPE '\\' OR lower(regexp_replace(coalesce(p.address_detail, ''),"
                + " '\\s+', '', 'g')) LIKE :unitKeyword ESCAPE '\\')");
  }
}
