package com.sairo.be.domain.home.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.billing.service.BillingNoticeTemplate;
import com.sairo.be.domain.home.repository.NotificationDeliveryRepository.SubscriptionState;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class NotificationEmailFreshnessTest {

  private static Optional<SubscriptionState> state(String status, boolean cancelling) {
    return Optional.of(new SubscriptionState(status, cancelling));
  }

  @Test
  void 판정에_쓰는_사건_코드는_모두_실제_안내_템플릿_이름이다() {
    Set<String> names = new HashSet<>();
    for (BillingNoticeTemplate template : BillingNoticeTemplate.values()) {
      names.add(template.name());
    }
    assertThat(names)
        .containsAll(NotificationEmailFreshness.FORWARD_LOOKING)
        .containsAll(NotificationEmailFreshness.CLEARED_BY_PAYMENT)
        .containsAll(NotificationEmailFreshness.NEEDS_CANCELLATION);
  }

  @Test
  void 앞날_안내는_구독이_없거나_끝났거나_해지_예약이면_보내지_않는다() {
    for (String code : NotificationEmailFreshness.FORWARD_LOOKING) {
      assertThat(NotificationEmailFreshness.isStale(code, Optional.empty())).as(code).isTrue();
      assertThat(NotificationEmailFreshness.isStale(code, state("ENDED", false))).as(code).isTrue();
      assertThat(NotificationEmailFreshness.isStale(code, state("ACTIVE", true))).as(code).isTrue();
      assertThat(NotificationEmailFreshness.isStale(code, state("ACTIVE", false)))
          .as(code)
          .isFalse();
      assertThat(NotificationEmailFreshness.isStale(code, state("TRIAL", false)))
          .as(code)
          .isFalse();
    }
  }

  @Test
  void 결제가_성사되어_구독이_정상이면_결제_필요_안내는_보내지_않는다() {
    for (String code : NotificationEmailFreshness.CLEARED_BY_PAYMENT) {
      assertThat(NotificationEmailFreshness.isStale(code, state("ACTIVE", false)))
          .as(code)
          .isTrue();
      assertThat(NotificationEmailFreshness.isStale(code, state("PAST_DUE_GRACE", false)))
          .as(code)
          .isFalse();
    }
  }

  @Test
  void 해지_예약_안내는_해지_예약이_풀렸으면_보내지_않는다() {
    assertThat(NotificationEmailFreshness.isStale("CANCELLATION_SCHEDULED", state("ACTIVE", false)))
        .isTrue();
    assertThat(NotificationEmailFreshness.isStale("CANCELLATION_SCHEDULED", state("ACTIVE", true)))
        .isFalse();
  }

  @Test
  void 환불_종료_결제_결과_안내는_지난_사실이라_상태와_상관없이_보낸다() {
    for (String code :
        new String[] {
          "REFUND_APPROVED",
          "REFUND_COMPLETED",
          "REFUND_FAILED",
          "SUBSCRIPTION_ENDED_BY_FULL_REFUND",
          "PAYMENT_SUCCEEDED_FIRST",
          "PAYMENT_RESULT_PENDING"
        }) {
      assertThat(NotificationEmailFreshness.isStale(code, state("ENDED", false)))
          .as(code)
          .isFalse();
      assertThat(NotificationEmailFreshness.isStale(code, Optional.empty())).as(code).isFalse();
    }
    assertThat(NotificationEmailFreshness.isStale(null, Optional.empty())).isFalse();
  }
}
