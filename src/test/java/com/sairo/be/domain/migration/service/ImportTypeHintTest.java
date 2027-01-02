package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import java.util.List;
import org.junit.jupiter.api.Test;

class ImportTypeHintTest {

  private static final List<ImportTargetType> ALL = List.of(ImportTargetType.values());
  private static final List<String> CUSTOMERS = List.of("고객번호", "고객명", "연락처", "이메일");
  private static final List<String> PROPERTIES = List.of("매물번호", "매물명", "기본주소", "상세주소", "전용면적(㎡)");
  private static final List<String> CONTRACTS =
      List.of("계약번호", "계약일", "임대인", "임차인", "만기일", "보증금", "월세");

  private final RuleBasedHeaderMappingSuggester suggester = new RuleBasedHeaderMappingSuggester();

  @Test
  void 열_이름이_다른_종류에_뚜렷이_맞으면_그_종류를_알린다() {
    assertThat(find(ImportTargetType.PROPERTY, CUSTOMERS)).isEqualTo(ImportTargetType.CUSTOMER);
    assertThat(find(ImportTargetType.CUSTOMER, PROPERTIES)).isEqualTo(ImportTargetType.PROPERTY);
    assertThat(find(ImportTargetType.PROPERTY, CONTRACTS)).isEqualTo(ImportTargetType.CONTRACT);
  }

  @Test
  void 고른_종류에_맞거나_알_수_없으면_알리지_않는다() {
    assertThat(find(ImportTargetType.CUSTOMER, CUSTOMERS)).isNull();
    assertThat(find(ImportTargetType.PROPERTY, PROPERTIES)).isNull();
    assertThat(find(ImportTargetType.CONTRACT, CONTRACTS)).isNull();
    assertThat(find(ImportTargetType.CUSTOMER, List.of("이름", "비고", "번호"))).isNull();
  }

  @Test
  void 쓸_수_없는_종류는_알리지_않는다() {
    assertThat(
            ImportTypeHint.find(
                suggester,
                ImportTargetType.CUSTOMER,
                List.of(ImportTargetType.CUSTOMER, ImportTargetType.PROPERTY),
                List.of("계약번호", "계약일", "임대인", "임차인", "만기일")))
        .isNull();
  }

  private ImportTargetType find(ImportTargetType chosen, List<String> headers) {
    return ImportTypeHint.find(suggester, chosen, ALL, headers);
  }
}
