package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.entity.RefundRequest;
import com.sairo.be.domain.billing.service.RefundProcessingService.PgCheckDecision;
import com.sairo.be.global.port.PaymentGateway.CancelRecord;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGateway.TransactionSnapshot;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 다시 열기·다시 보내기 전 PG 조회 판정 규칙이다. 확정할 수 없으면 새 취소를 허용하지 않는다. */
class RefundPgCheckEvaluationTest {

  private static RefundRequest refund(long id, long amount) {
    RefundRequest refund = mock(RefundRequest.class);
    when(refund.getId()).thenReturn(id);
    when(refund.getRefundAmount()).thenReturn(amount);
    return refund;
  }

  private static TransactionSnapshot snapshot(long approved, long cancelled, CancelRecord... c) {
    return new TransactionSnapshot(PaymentStatus.SUCCEEDED, approved, cancelled, List.of(c));
  }

  @Test
  void 조회_결과가_없거나_확정되지_않았으면_허용하지_않는다() {
    RefundRequest refund = refund(7, 5_000);
    assertThat(RefundProcessingService.evaluate(refund, 0, null))
        .isEqualTo(PgCheckDecision.UNCONFIRMED);
    assertThat(
            RefundProcessingService.evaluate(
                refund, 0, new TransactionSnapshot(PaymentStatus.VERIFYING, null, null)))
        .isEqualTo(PgCheckDecision.UNCONFIRMED);
    assertThat(
            RefundProcessingService.evaluate(
                refund, 0, new TransactionSnapshot(PaymentStatus.FAILED, null, null)))
        .isEqualTo(PgCheckDecision.UNCONFIRMED);
    assertThat(
            RefundProcessingService.evaluate(
                refund, 0, new TransactionSnapshot(PaymentStatus.SUCCEEDED, 30_000L, null)))
        .isEqualTo(PgCheckDecision.UNCONFIRMED);
    assertThat(
            RefundProcessingService.evaluate(
                refund, 0, new TransactionSnapshot(PaymentStatus.SUCCEEDED, null, 0L)))
        .isEqualTo(PgCheckDecision.UNCONFIRMED);
  }

  @Test
  void 취소가_없고_내부_누계와_같고_잔액이_충분하면_허용한다() {
    assertThat(RefundProcessingService.evaluate(refund(7, 5_000), 0, snapshot(30_000, 0)))
        .isEqualTo(PgCheckDecision.SAFE);
    assertThat(RefundProcessingService.evaluate(refund(7, 5_000), 10_000, snapshot(30_000, 10_000)))
        .isEqualTo(PgCheckDecision.SAFE);
  }

  @Test
  void 이_환불_참조의_취소가_금액까지_같으면_이미_취소된_것으로_본다() {
    CancelRecord own = new CancelRecord(5_000, "c1", "사이로 구독 이용료 환불 [환불 R7-abcdefgh]");
    assertThat(RefundProcessingService.evaluate(refund(7, 5_000), 0, snapshot(30_000, 5_000, own)))
        .isEqualTo(PgCheckDecision.ALREADY_CANCELED);
  }

  @Test
  void 이_환불_참조의_취소_금액이_다르면_금액_불일치로_막는다() {
    CancelRecord own = new CancelRecord(2_000, "c1", "[환불 R7-abcdefgh]");
    assertThat(RefundProcessingService.evaluate(refund(7, 5_000), 0, snapshot(30_000, 2_000, own)))
        .isEqualTo(PgCheckDecision.AMOUNT_MISMATCH);
  }

  @Test
  void 환불_ID가_앞자리만_같은_다른_환불의_취소는_이_환불의_것으로_보지_않는다() {
    CancelRecord other = new CancelRecord(5_000, "c1", "[환불 R77-abcdefgh]");
    assertThat(
            RefundProcessingService.evaluate(refund(7, 5_000), 0, snapshot(30_000, 5_000, other)))
        .isEqualTo(PgCheckDecision.UNATTRIBUTED);
  }

  @Test
  void PG_취소_누계가_내부_완료_누계와_다르면_가릴_수_없어_막는다() {
    assertThat(RefundProcessingService.evaluate(refund(7, 5_000), 0, snapshot(30_000, 1_000)))
        .isEqualTo(PgCheckDecision.UNATTRIBUTED);
    assertThat(RefundProcessingService.evaluate(refund(7, 5_000), 4_000, snapshot(30_000, 0)))
        .isEqualTo(PgCheckDecision.UNATTRIBUTED);
  }

  @Test
  void PG_잔액이_환불_금액보다_작으면_막는다() {
    assertThat(RefundProcessingService.evaluate(refund(7, 5_000), 26_000, snapshot(30_000, 26_000)))
        .isEqualTo(PgCheckDecision.INSUFFICIENT_PG_BALANCE);
  }

  @Test
  void 이_환불의_취소가_있어도_PG_취소_누계가_내부_완료_누계와_이_취소의_합과_다르면_자동_완료하지_않는다() {
    CancelRecord own = new CancelRecord(5_000, "c1", "[환불 R7-abcdefgh]");
    assertThat(RefundProcessingService.evaluate(refund(7, 5_000), 0, snapshot(30_000, 7_000, own)))
        .isEqualTo(PgCheckDecision.UNATTRIBUTED);
    assertThat(
            RefundProcessingService.evaluate(refund(7, 5_000), 2_000, snapshot(30_000, 7_000, own)))
        .isEqualTo(PgCheckDecision.ALREADY_CANCELED);
  }
}
