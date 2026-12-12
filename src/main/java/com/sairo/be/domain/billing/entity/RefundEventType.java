package com.sairo.be.domain.billing.entity;

public enum RefundEventType {
  INVOICE,
  SUBSCRIPTION_CANCELLATION,
  AUTH_SUSPENSION,
  SERVICE_INCIDENT,
  LATE_APPROVAL,
  POLICY_COMPENSATION,
  USER_REQUEST
}
