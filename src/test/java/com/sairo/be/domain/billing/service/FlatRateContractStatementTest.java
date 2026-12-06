package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class FlatRateContractStatementTest {

  @Test
  void statementStatesTheExactTermsAndThatNoPaymentRuns() {
    String statement =
        FlatRateContractService.trialStatement(
            "개인", 1, 39000, 3545, LocalDate.of(2027, 7, 1), "v1");
    assertThat(statement)
        .contains("개인 정액 요금제(업무 이용 정원 1명)")
        .contains("39,000원(부가가치세 3,545원 포함)")
        .contains("2027년 7월 1일 이후에도")
        .contains("구독 구매 약관 v1")
        .contains("결제가 실행되지 않으며");
  }

  @Test
  void generalStatementHasNoChargeDateAndRequiresSeparateApproval() {
    String statement = FlatRateContractService.generalStatement("프로", 3, 59000, 5364, "v1");
    assertThat(statement)
        .contains("프로 정액 요금제(업무 이용 정원 3명) 첫 유료 계약을 신청합니다")
        .contains("59,000원(부가가치세 5,364원 포함)")
        .contains("유료 이용 대상 확인과 별도 결제 승인")
        .doesNotContain("부터 매월 청구");
  }

  @Test
  void currentTermsStatementNamesTheNewPriceAndTheEarlierTrialQuote() {
    String statement =
        FlatRateContractService.currentTermsTrialStatement(
            "개인", 1, 42000, 3818, 39000L, LocalDate.of(2027, 7, 1), false, "v2");
    assertThat(statement)
        .contains("현재 시행 중인 가격표와 약관 기준으로 확정합니다")
        .contains("42,000원(부가가치세 3,818원 포함)")
        .contains("월 39,000원에서 바뀐 금액입니다")
        .contains("2027년 7월 1일 이후에도")
        .contains("자동으로 전환되거나 결제되지 않습니다")
        .contains("구독 구매 약관 v2에 동의합니다")
        .contains("이 확정으로 결제가 실행되지 않습니다");
  }

  @Test
  void statementAfterTheFreePeriodRequiresSeparateConsentAndFirstPayment() {
    String statement =
        FlatRateContractService.currentTermsTrialStatement(
            "개인", 1, 39000, 3545, null, LocalDate.of(2027, 3, 1), true, "v1");
    assertThat(statement)
        .contains("2027년 3월 1일에 끝났습니다")
        .contains("자동 갱신 결제에 따로 동의하고 첫 결제를 직접 승인해야")
        .contains("어떤 금액도 청구되지 않습니다")
        .doesNotContain("바뀐 금액")
        .doesNotContain("이후에도 이용하려면");
  }

  @Test
  void generalFirstPaidStatementHasNoFreePeriodAndNeedsAnExplicitFirstPayment() {
    String statement =
        FlatRateContractService.generalFirstPaidStatement("비즈니스", 5, 79000, 7182, "v1");
    assertThat(statement)
        .contains("비즈니스 정액 요금제(업무 이용 정원 5명) 첫 유료 계약을 확정합니다")
        .contains("79,000원(부가가치세 7,182원 포함)")
        .contains("무료 이용 기간은 없습니다")
        .contains("자동 갱신 결제에 따로 동의하고 첫 결제를 직접")
        .contains("첫 결제가 성공하기 전에는 유료 이용이 시작되지 않고");
  }

  @Test
  void hashIsLowercaseUtf8Sha256() {
    assertThat(FlatRateContractService.sha256("abc"))
        .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    assertThat(FlatRateContractService.sha256("개인")).hasSize(64).matches("[0-9a-f]{64}");
  }
}
