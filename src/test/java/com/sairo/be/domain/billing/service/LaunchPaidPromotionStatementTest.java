package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class LaunchPaidPromotionStatementTest {

  @Test
  void 계약_확정_문구에_해지와_환불_기준_안내가_들어_있다() {
    String statement =
        LaunchPaidPromotionService.contractStatement(
            "개인", 1, 39_000, 3_545, 50, 19_500, 1_773, 3, "1.1");

    assertThat(statement)
        .contains("정상 월 이용료는 39,000원")
        .contains("첫 1개월은 정상 월 이용료에서 50% 할인한 19,500원")
        .contains("3개월은 이용료를 청구하지 않고")
        .contains(LaunchPaidPromotionService.CANCELLATION_REFUND_NOTICE)
        .endsWith(LaunchPaidPromotionService.CANCELLATION_REFUND_NOTICE);
  }

  @Test
  void 해지와_환불_안내는_이미_결제한_기간과_무료_기간의_환불_기준을_밝힌다() {
    assertThat(LaunchPaidPromotionService.CANCELLATION_REFUND_NOTICE)
        .contains("해지는 구독 화면에서 언제든 예약할 수 있으며")
        .contains("다음 결제부터 청구되지 않습니다")
        .contains("이미 결제한 이용 기간은 해지만으로는 환불하지 않으며")
        .contains("무료 기간은 청구서가 없으므로 금액으로 환불하지 않습니다")
        .contains("구독 구매 약관의 환불 조항에 따릅니다")
        .contains("관련 법령에 따른 청약철회 등 이용자의 권리는 제한되지 않습니다");
  }
}
