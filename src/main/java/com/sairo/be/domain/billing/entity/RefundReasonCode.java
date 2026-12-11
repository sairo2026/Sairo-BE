package com.sairo.be.domain.billing.entity;

public enum RefundReasonCode {
  CANCELLATION(RefundEventType.SUBSCRIPTION_CANCELLATION),
  AUTH_SUSPENSION(RefundEventType.AUTH_SUSPENSION),
  DUPLICATE_CHARGE(RefundEventType.INVOICE),
  INCORRECT_CHARGE(RefundEventType.INVOICE),
  SERVICE_FAILURE(RefundEventType.SERVICE_INCIDENT),
  LATE_APPROVAL(RefundEventType.LATE_APPROVAL),
  POLICY_COMPENSATION(RefundEventType.POLICY_COMPENSATION),
  WITHDRAWAL_REQUEST(RefundEventType.USER_REQUEST),
  LEGAL_WITHDRAWAL(RefundEventType.USER_REQUEST),
  FIRST_PAYMENT_FULL_REFUND(RefundEventType.USER_REQUEST),
  OTHER(RefundEventType.USER_REQUEST);

  private final RefundEventType eventType;

  RefundReasonCode(RefundEventType eventType) {
    this.eventType = eventType;
  }

  public RefundEventType eventType() {
    return eventType;
  }

  public boolean isInvoiceEvent() {
    return eventType == RefundEventType.INVOICE;
  }

  public boolean isUserRequest() {
    return eventType == RefundEventType.USER_REQUEST;
  }

  public boolean endsSubscriptionWhenFullFirstPayment() {
    return this == WITHDRAWAL_REQUEST
        || this == LEGAL_WITHDRAWAL
        || this == FIRST_PAYMENT_FULL_REFUND;
  }
}
