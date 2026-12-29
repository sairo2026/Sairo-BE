package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.FlatRateTerms;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BillingContextServiceOpeningTest {

  private static final long OFFICE = 20L;

  private final SubscriptionRepository subscriptions = mock(SubscriptionRepository.class);
  private final BillingQueryRepository queries = mock(BillingQueryRepository.class);
  private final LiveBillingOpenings openings = mock(LiveBillingOpenings.class);
  private final Clock clock = Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC);
  private final Subscription subscription = mock(Subscription.class);

  @BeforeEach
  void contract() {
    when(subscription.getOfficeId()).thenReturn(OFFICE);
    when(subscription.getStatus()).thenReturn(SubscriptionStatus.PRE_PAYMENT);
    when(queries.hasFlatRateContract(OFFICE)).thenReturn(true);
    when(queries.hasFlatRatePaidConsent(OFFICE)).thenReturn(true);
    when(queries.flatRateChargeOpen(OFFICE)).thenReturn(true);
    when(queries.findFlatRateTerms(OFFICE))
        .thenReturn(
            Optional.of(
                new FlatRateTerms(
                    UUID.randomUUID(),
                    LaunchPaidPromotionService.KIND,
                    "BUSINESS_BASIC",
                    1,
                    5,
                    33_000L,
                    3_000L,
                    1000,
                    "v1")));
  }

  private BillingContextService service(boolean promotionEnabled, List<Long> environmentOffices) {
    return new BillingContextService(
        subscriptions, queries, clock, false, promotionEnabled, environmentOffices, true, openings);
  }

  @Test
  void 환경이_닫혀_있고_개방도_없으면_프로모션_첫_결제_경로는_기능_미개방이다() {
    assertThatThrownBy(() -> service(false, List.of()).requirePaidRouteAvailable(subscription))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).getErrorCode())
        .isEqualTo(ErrorCode.FEATURE_NOT_OPEN);
  }

  @Test
  void DB로_연_사무소는_프로모션_첫_결제_경로를_통과한다() {
    when(openings.isOpen(OFFICE)).thenReturn(true);

    assertThatCode(() -> service(false, List.of()).requirePaidRouteAvailable(subscription))
        .doesNotThrowAnyException();
  }

  @Test
  void 환경이_허용한_일반_사무소는_시험_분류만_확인한다() {
    assertThatCode(() -> service(true, List.of()).requirePaidRouteAvailable(subscription))
        .doesNotThrowAnyException();
    assertThatCode(() -> service(false, List.of(OFFICE)).requirePaidRouteAvailable(subscription))
        .doesNotThrowAnyException();
    verify(openings, times(2)).isNewInternalTestOffice(OFFICE);
    verifyNoMoreInteractions(openings);
  }

  @Test
  void 시험_사무소는_환경_개방만으로_프로모션_첫_결제를_허용하지_않는다() {
    when(openings.isNewInternalTestOffice(OFFICE)).thenReturn(true);
    assertThatThrownBy(() -> service(true, List.of(OFFICE)).requirePaidRouteAvailable(subscription))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).getErrorCode())
        .isEqualTo(ErrorCode.FEATURE_NOT_OPEN);
  }

  @Test
  void 다른_사무소를_열어도_이_사무소는_기능_미개방이다() {
    when(openings.isOpen(21L)).thenReturn(true);

    assertThatThrownBy(() -> service(false, List.of()).requirePaidRouteAvailable(subscription))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).getErrorCode())
        .isEqualTo(ErrorCode.FEATURE_NOT_OPEN);
  }

  @Test
  void 정상_요금_첫_결제_경로도_연_사무소만_통과하고_내부_시험_사무소는_제외한다() {
    when(queries.findFlatRateTerms(OFFICE))
        .thenReturn(
            Optional.of(
                new FlatRateTerms(
                    UUID.randomUUID(),
                    "GENERAL_FIRST_PAID",
                    "PERSONAL",
                    1,
                    1,
                    39_000L,
                    3_545L,
                    1000,
                    "v1")));
    BillingContextService service = service(true, List.of(OFFICE));
    assertThat(service.generalFirstPaidOpenFor(OFFICE)).isFalse();
    assertThatThrownBy(() -> service.requirePaidRouteAvailable(subscription))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).getErrorCode())
        .isEqualTo(ErrorCode.FEATURE_NOT_OPEN);

    when(openings.isOpen(OFFICE)).thenReturn(true);
    assertThat(service.generalFirstPaidOpenFor(OFFICE)).isTrue();
    assertThat(service.generalFirstPaidOfficeOpen(21L)).isFalse();
    assertThatCode(() -> service.requirePaidRouteAvailable(subscription))
        .doesNotThrowAnyException();

    when(openings.isNewInternalTestOffice(OFFICE)).thenReturn(true);
    assertThat(service.generalFirstPaidOpenFor(OFFICE)).isFalse();
    assertThat(service.generalFirstPaidOfficeOpen(OFFICE)).isFalse();

    when(openings.isNewInternalTestOffice(OFFICE)).thenReturn(false);
    when(openings.isClassifiedInternalTestOffice(OFFICE)).thenReturn(true);
    assertThat(service.generalFirstPaidOpenFor(OFFICE)).isFalse();
    assertThat(service.generalFirstPaidOfficeOpen(OFFICE)).isFalse();
    assertThat(service.launchPaidPromotionOpenFor(OFFICE)).isTrue();
  }

  @Test
  void 개방_정보가_없는_기존_생성자는_환경만_본다() {
    BillingContextService legacy =
        new BillingContextService(subscriptions, queries, clock, false, false, List.of(), true);

    assertThatThrownBy(() -> legacy.requirePaidRouteAvailable(subscription))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).getErrorCode())
        .isEqualTo(ErrorCode.FEATURE_NOT_OPEN);
  }
}
