package com.sairo.be.domain.home.service;

import com.sairo.be.domain.home.repository.NotificationDeliveryRepository.SubscriptionState;
import java.util.Optional;
import java.util.Set;

/** 발송 직전에 구독 상태가 알림을 만든 사건과 아직 맞는지 본다. 사건 코드는 BillingNoticeTemplate 이름이다. */
final class NotificationEmailFreshness {

  static final Set<String> FORWARD_LOOKING =
      Set.of(
          "TRIAL_ENDING",
          "LAUNCH_TRIAL_ENDING",
          "PAYMENT_UPCOMING",
          "PAYMENT_UPCOMING_FLAT_RATE",
          "PRICE_INCREASE",
          "PRICE_DECREASE_OR_SAME",
          "START_CUSTOMER_GUARANTEE_ENDING",
          "PURCHASE_CONSENT_NEEDED_BEFORE_RENEWAL",
          "LAUNCH_RENEWAL_CONSENT");

  static final Set<String> CLEARED_BY_PAYMENT =
      Set.of("TRIAL_ENDED_PAYMENT_NEEDED", "PAYMENT_FAILED", "SUSPENSION_STARTED");

  static final Set<String> NEEDS_CANCELLATION = Set.of("CANCELLATION_SCHEDULED");

  private NotificationEmailFreshness() {}

  static boolean isStale(String eventCode, Optional<SubscriptionState> state) {
    if (eventCode == null) {
      return false;
    }
    if (FORWARD_LOOKING.contains(eventCode)) {
      return state.isEmpty()
          || "ENDED".equals(state.get().status())
          || state.get().cancellationScheduled();
    }
    if (CLEARED_BY_PAYMENT.contains(eventCode)) {
      return state.isPresent() && "ACTIVE".equals(state.get().status());
    }
    if (NEEDS_CANCELLATION.contains(eventCode)) {
      return state.isEmpty() || !state.get().cancellationScheduled();
    }
    return false;
  }
}
