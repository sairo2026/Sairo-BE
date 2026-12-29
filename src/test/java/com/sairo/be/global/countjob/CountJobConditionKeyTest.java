package com.sairo.be.global.countjob;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.customer.service.CustomerQueryService;
import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import com.sairo.be.domain.property.service.PropertyQueryService;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CountJobConditionKeyTest {

  private static PropertyListRequest property(String keyword, Long categoryId) {
    return new PropertyListRequest(
        keyword,
        categoryId,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  @Test
  void 고객_조건_키는_키워드_없음과_문자열_null과_구분자_포함_값을_서로_다르게_만든다() {
    List<String> keys =
        List.of(
            CustomerQueryService.countJobCondition(null, null, null),
            CustomerQueryService.countJobCondition("null", null, null),
            CustomerQueryService.countJobCondition("~", null, null),
            CustomerQueryService.countJobCondition("가|나", null, null),
            CustomerQueryService.countJobCondition("가", "OTHER", null),
            CustomerQueryService.countJobCondition("가", null, true),
            CustomerQueryService.countJobCondition("가", null, false));
    Set<String> distinct = new HashSet<>(keys);
    assertThat(distinct).hasSameSizeAs(keys);
  }

  @Test
  void 같은_조건은_공백_차이가_있어도_같은_키가_된다() {
    assertThat(CustomerQueryService.countJobCondition(" 가나 ", null, false))
        .isEqualTo(CustomerQueryService.countJobCondition("가나", null, false));
  }

  @Test
  void 매물_조건_키도_키워드_없음과_문자열_null을_구분한다() {
    String none = PropertyQueryService.countJobCondition(property(null, 1L));
    String text = PropertyQueryService.countJobCondition(property("null", 1L));
    String other = PropertyQueryService.countJobCondition(property("null", 2L));
    assertThat(none).isNotEqualTo(text);
    assertThat(text).isNotEqualTo(other);
    assertThat(PropertyQueryService.countJobCondition(property("null", 1L))).isEqualTo(text);
  }

  @Test
  void 매물_조건_키는_검색_규칙_버전을_앞에_붙여_구_규칙_결과를_재사용하지_않는다() {
    String key = PropertyQueryService.countJobCondition(property("101동 1203호", null));
    assertThat(key).startsWith("detail2#");
    assertThat(PropertyQueryService.countJobCondition(property(null, null)))
        .startsWith("detail2#~#");
  }
}
