package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class BillingContextServiceLegacyPurchaseTest {

  private final SubscriptionRepository subscriptions = mock(SubscriptionRepository.class);
  private final BillingQueryRepository queries = mock(BillingQueryRepository.class);
  private final Clock clock = Clock.fixed(Instant.parse("2026-12-09T00:00:00Z"), ZoneOffset.UTC);
  private final Subscription subscription = mock(Subscription.class);

  private BillingContextService service(boolean legacyPurchaseEnabled) {
    when(subscription.getId()).thenReturn(10L);
    when(subscription.getOfficeId()).thenReturn(20L);
    return new BillingContextService(
        subscriptions, queries, clock, false, false, List.of(), legacyPurchaseEnabled);
  }

  @Test
  void 기존_구매_경로를_닫으면_계약이_없는_사무소도_구매와_첫_결제를_기능_미개방으로_거절한다() {
    BillingContextService closed = service(false);

    assertThatThrownBy(() -> closed.requireLegacyPurchaseAvailable(subscription))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).getErrorCode())
        .isEqualTo(ErrorCode.FEATURE_NOT_OPEN);
    assertThatThrownBy(() -> closed.requirePaidRouteAvailable(subscription))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).getErrorCode())
        .isEqualTo(ErrorCode.FEATURE_NOT_OPEN);
  }

  @Test
  void 기존_구매_경로를_열면_계약과_체험_자격이_없는_사무소는_그대로_통과한다() {
    BillingContextService open = service(true);

    assertThatCode(() -> open.requireLegacyPurchaseAvailable(subscription))
        .doesNotThrowAnyException();
    assertThatCode(() -> open.requirePaidRouteAvailable(subscription)).doesNotThrowAnyException();
  }
}
