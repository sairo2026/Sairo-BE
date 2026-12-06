package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.billing.repository.BillingQueryRepository.FlatRateTerms;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class FlatRatePaidConversionStatementTest {

  private static final FlatRateTerms CONTRACT =
      new FlatRateTerms(
          UUID.randomUUID(), "GENERAL_FIRST_PAID", "PRO", 1, 3, 59000, 5364, 1000, "v1");

  @Test
  void consentStatementKeepsTheContractAmountUnderTheTermsBeingAgreed() {
    String statement = FlatRatePaidConversionService.statement("프로", CONTRACT, "v2", false);
    assertThat(statement)
        .contains("프로 정액 요금제(업무 이용 정원 3명)")
        .contains("59,000원(부가가치세 5,364원 포함)")
        .contains("첫 결제가 성공하기 전에는 유료 이용이 시작되지 않고")
        .contains("구독 구매 약관 v2에 동의합니다")
        .doesNotContain("약관 v1");
  }

  @Test
  void reconsentStatementKeepsTheAmountAndNamesTheAgreedTerms() {
    String statement = FlatRatePaidConversionService.statement("프로", CONTRACT, "v2", true);
    assertThat(statement)
        .contains("요금과 정원은 그대로")
        .contains("59,000원")
        .contains("구독 구매 약관 v2에 동의합니다");
    assertThat(FlatRatePaidConversionService.statementVersion(true))
        .isEqualTo("FLAT_RATE_PAID_RECONSENT_V1");
  }
}
