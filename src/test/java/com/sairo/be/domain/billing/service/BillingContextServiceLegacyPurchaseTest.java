package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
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

  @Test
  void 보존된_기존_유료_구독은_동의_경로를_유지한다() {
    when(subscription.getCurrentPeriodStart()).thenReturn(clock.instant().minusSeconds(60));
    BillingContextService closed = service(false);

    assertThatCode(() -> closed.requireLegacyPurchaseAvailable(subscription))
        .doesNotThrowAnyException();
  }

  @Test
  void 기존_체험_구독의_서명된_구매_동의를_보존한다() {
    when(subscription.getTrialStartedAt()).thenReturn(clock.instant().minusSeconds(60));
    when(queries.hasSignedLegacyTrialPurchase(10L)).thenReturn(true);
    BillingContextService closed = service(false);

    assertThatCode(() -> closed.requireLegacyPurchaseAvailable(subscription))
        .doesNotThrowAnyException();
  }

  @Test
  void 사무소의_기존_요금_조회도_동일한_구독과_계약_조건을_따른다() {
    BillingContextService closed = service(false);
    assertThat(closed.legacyPurchaseAvailable(20L)).isFalse();

    when(subscriptions.findByOfficeId(20L)).thenReturn(Optional.of(subscription));
    assertThat(closed.legacyPurchaseAvailable(20L)).isFalse();

    when(subscription.getCurrentPeriodStart()).thenReturn(clock.instant().minusSeconds(60));
    assertThat(closed.legacyPurchaseAvailable(20L)).isTrue();

    when(queries.hasFlatRateContract(20L)).thenReturn(true);
    assertThat(closed.legacyPurchaseAvailable(20L)).isFalse();
  }

  @Test
  void 출시_계약_환불_종료는_구매_경로_설정과_무관하게_구요금으로_돌아가지_않는다() {
    when(subscription.getCurrentPeriodStart()).thenReturn(clock.instant().minusSeconds(600));
    when(subscription.getStatus()).thenReturn(SubscriptionStatus.ENDED);
    when(subscription.getEndedAt()).thenReturn(clock.instant().minusSeconds(120));
    when(queries.hasLaunchRefundClosure(20L, 10L)).thenReturn(true);
    when(subscriptions.findByOfficeId(20L)).thenReturn(Optional.of(subscription));
    for (boolean enabled : List.of(false, true)) {
      BillingContextService context = service(enabled);
      assertThat(context.legacyPurchaseAvailable(20L)).isFalse();
      assertThatThrownBy(() -> context.requirePaidRouteAvailable(subscription))
          .isInstanceOf(BusinessException.class)
          .extracting("errorCode")
          .isEqualTo(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  @Test
  void 이전_환불_기록이_새_정액_계약의_유효한_구매_동의를_막지_않는다() {
    BillingContextService context = service(false);
    when(queries.hasLaunchRefundClosure(20L, 10L)).thenReturn(true);
    when(queries.hasFlatRateContract(20L)).thenReturn(true);
    when(queries.hasFlatRatePaidConsent(20L)).thenReturn(true);
    when(queries.flatRateChargeOpen(20L)).thenReturn(true);
    when(subscription.getStatus()).thenReturn(SubscriptionStatus.ACTIVE);
    assertThat(context.legacyPurchaseAvailable(subscription)).isFalse();
    assertThatCode(() -> context.requirePaidRouteAvailable(subscription))
        .doesNotThrowAnyException();
  }

  @Test
  void 종료된_기존_구독은_반환_기간이_지나면_구형_구매_조건을_다시_사용할_수_없다() {
    BillingContextService closed = service(false);
    when(subscription.getCurrentPeriodStart()).thenReturn(clock.instant().minusSeconds(600));
    when(subscription.getStatus()).thenReturn(SubscriptionStatus.ENDED);
    when(subscription.getEndedAt()).thenReturn(clock.instant().minusSeconds(120));
    assertThat(closed.legacyPurchaseAvailable(subscription)).isTrue();

    when(subscription.getEndedAt()).thenReturn(clock.instant().minusSeconds(365L * 24 * 60 * 60));
    assertThat(closed.legacyPurchaseAvailable(subscription)).isFalse();
  }
}
