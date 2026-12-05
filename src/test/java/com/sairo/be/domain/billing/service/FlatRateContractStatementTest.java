package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class FlatRateContractStatementTest {

  @Test
  void statementStatesTheExactTermsAndThatNoPaymentRuns() {
    String statement =
        FlatRateContractService.statement("개인", 1, 39000, 3545, LocalDate.of(2027, 7, 1), "v1");
    assertThat(statement)
        .contains("개인 정액 요금제(업무 이용 정원 1명)")
        .contains("39,000원(부가가치세 3,545원 포함)")
        .contains("2027년 7월 1일부터")
        .contains("구독 구매 약관 v1")
        .contains("결제가 실행되지 않으며");
  }

  @Test
  void hashIsLowercaseUtf8Sha256() {
    assertThat(FlatRateContractService.sha256("abc"))
        .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    assertThat(FlatRateContractService.sha256("개인")).hasSize(64).matches("[0-9a-f]{64}");
  }
}
