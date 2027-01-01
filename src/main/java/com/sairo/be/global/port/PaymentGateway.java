package com.sairo.be.global.port;

import java.time.Instant;
import java.util.List;

public interface PaymentGateway {

  /** 주문 조회에서 결제대행사가 그 주문을 모른다고 답할 때의 실패 코드다. */
  String ORDER_NOT_FOUND = "NOT_FOUND";

  String PARTIAL_CANCELED = "PARTIAL_CANCELED";

  default PgProvenance provenance() {
    return PgProvenance.UNKNOWN;
  }

  BillingKeyResult issueBillingKey(String authKey, String customerKey);

  PaymentResult charge(ChargeCommand command);

  default PaymentResult charge(ChargeCommand command, Runnable beforeSending) {
    beforeSending.run();
    return charge(command);
  }

  PaymentResult confirm(ConfirmCommand command);

  PaymentResult cancel(String paymentKey, String reason);

  /** 결제를 취소한다. 성공 결과의 paymentKey 자리에는 취소 거래 키를 담고, 결제대행사가 주지 않으면 결제 키를 담는다. */
  default PaymentResult cancel(CancelCommand command) {
    return cancel(command.paymentKey(), command.reason());
  }

  default void deleteBillingKey(String billingKey) {}

  PaymentResult inquire(String orderId);

  /** 기대 승인액을 알 때의 주문 조회다. 응답 금액을 대조하지 않는 구현은 금액 없는 조회로 대신한다. */
  default PaymentResult inquire(String orderId, long expectedAmount) {
    return inquire(orderId);
  }

  /**
   * 대사용 거래 조회다. 승인 여부와 승인액·취소 누계, 완료된 취소 거래 목록을 돌려준다. 금액을 알 수 없는 구현은 금액을 null로 둔다. 전액 취소된 결제도 승인은
   * 있었으므로 승인으로 돌려준다.
   */
  default TransactionSnapshot lookup(String orderId) {
    PaymentResult result = inquire(orderId);
    return new TransactionSnapshot(result.status(), null, null);
  }

  /**
   * 기간 안의 PG 거래 목록이다. 내부 기록 없는 PG 거래를 찾는 대사에 쓴다. 조회를 지원하지 않으면 null이다. 조회에 실패하거나 한도에 닿아 끝까지 읽지 못하면
   * 일부만 돌려주지 않고 예외를 던진다.
   */
  default List<ListedTransaction> listTransactions(Instant from, Instant to) {
    return null;
  }

  class BillingKeyIssueException extends RuntimeException {

    public BillingKeyIssueException(String message) {
      super(message);
    }
  }

  /** 결제 대행사가 키·IP 정책 등으로 요청을 받지 않아 카드 실패와 구분해야 하는 상태다. */
  class PaymentGatewayUnavailableException extends RuntimeException {

    public PaymentGatewayUnavailableException(String message) {
      super(message);
    }
  }

  enum PaymentStatus {
    SUCCEEDED,
    FAILED,
    VERIFYING
  }

  /** PG 거래 목록의 한 건이다. status는 PG가 돌려준 거래 상태 그대로다. */
  record ListedTransaction(
      String orderId, String status, long amount, String transactionKey, Instant transactedAt) {}

  record BillingKeyResult(
      String billingKey, String cardIssuer, String maskedCardNumber, String merchantId) {

    public BillingKeyResult(String billingKey, String cardIssuer, String maskedCardNumber) {
      this(billingKey, cardIssuer, maskedCardNumber, null);
    }

    @Override
    public String toString() {
      return "BillingKeyResult[***]";
    }
  }

  record ChargeCommand(
      String billingKey,
      String customerKey,
      String orderId,
      long amount,
      String orderName,
      String idempotencyKey) {

    @Override
    public String toString() {
      return "ChargeCommand[orderId=" + orderId + ", amount=" + amount + "]";
    }
  }

  record ConfirmCommand(String paymentKey, String orderId, long amount) {}

  record CancelCommand(String paymentKey, String reason, Long amount, String idempotencyKey) {}

  record PaymentResult(
      PaymentStatus status,
      String paymentKey,
      String failureCode,
      String receiptUrl,
      String merchantId,
      Instant approvedAt) {
    public PaymentResult(
        PaymentStatus status,
        String paymentKey,
        String failureCode,
        String receiptUrl,
        String merchantId) {
      this(status, paymentKey, failureCode, receiptUrl, merchantId, null);
    }

    public PaymentResult(PaymentStatus status, String paymentKey, String failureCode) {
      this(status, paymentKey, failureCode, null, null);
    }

    public PaymentResult(
        PaymentStatus status, String paymentKey, String failureCode, String receiptUrl) {
      this(status, paymentKey, failureCode, receiptUrl, null);
    }
  }

  /**
   * 완료된 취소 한 건이다. transactionKey는 결제대행사의 취소 거래 키이고 reason은 취소 요청 때 보낸 취소 사유다. 빌링 결제의 취소 내역에는 요청을
   * 가리키는 다른 식별값이 없어, 취소 사유에 넣은 환불 참조로 어느 환불의 취소인지 가린다.
   */
  record CancelRecord(long amount, String transactionKey, String reason) {

    public CancelRecord(long amount, String transactionKey) {
      this(amount, transactionKey, null);
    }
  }

  record TransactionSnapshot(
      PaymentStatus status, Long approvedAmount, Long cancelledAmount, List<CancelRecord> cancels) {

    public TransactionSnapshot(PaymentStatus status, Long approvedAmount, Long cancelledAmount) {
      this(status, approvedAmount, cancelledAmount, List.of());
    }

    public TransactionSnapshot {
      cancels = cancels == null ? List.of() : List.copyOf(cancels);
    }

    /** 가장 나중에 완료된 취소 거래 키다. 없으면 null이다. */
    public String lastCancelTransactionKey() {
      return cancels.isEmpty() ? null : cancels.getLast().transactionKey();
    }
  }
}
