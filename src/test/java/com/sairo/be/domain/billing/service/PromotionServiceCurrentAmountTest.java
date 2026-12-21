package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.FlatRateTerms;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.PriceScheduleRow;
import com.sairo.be.domain.billing.repository.PromotionRepository;
import com.sairo.be.domain.billing.repository.PromotionRepository.Campaign;
import com.sairo.be.domain.billing.repository.PromotionRepository.Grant;
import com.sairo.be.domain.billing.repository.PromotionRepository.LaunchTerms;
import com.sairo.be.domain.billing.repository.SubscriptionCancellationRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.PriceScheduleSelector.PriceSelection;
import com.sairo.be.global.port.PromotionOperatorPort;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.security.RepresentativeAuthority;
import com.sairo.be.global.support.AdvisoryLock;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

class PromotionServiceCurrentAmountTest {

  private static final long OFFICE = 7L;
  private static final long GRANT = 11L;
  private static final Instant NOW = Instant.parse("2026-12-21T00:00:00Z");

  private final PromotionRepository promotions = mock(PromotionRepository.class);
  private final BillingQueryRepository queries = mock(BillingQueryRepository.class);
  private final PriceScheduleSelector prices = mock(PriceScheduleSelector.class);
  private final BillingContextService context = mock(BillingContextService.class);
  private PromotionService service;

  @BeforeEach
  void setUp() {
    service =
        new PromotionService(
            promotions,
            mock(SubscriptionRepository.class),
            mock(BillingInvoiceRepository.class),
            mock(SubscriptionCancellationRepository.class),
            queries,
            prices,
            context,
            mock(AdvisoryLock.class),
            mock(PromotionOperatorPort.class),
            mock(OperatorStepUpState.class),
            mock(RepresentativeAuthority.class),
            mock(TransactionTemplate.class),
            mock(SystemJobRunService.class),
            Clock.fixed(NOW, ZoneOffset.UTC));
    Grant grant =
        new Grant(
            GRANT,
            3L,
            OFFICE,
            5L,
            "ACTIVE",
            NOW.minusSeconds(86_400),
            NOW.plusSeconds(86_400L * 60),
            NOW.minusSeconds(86_400),
            NOW.plusSeconds(86_400L * 30));
    when(promotions.currentOrPendingGrantForOffice(OFFICE)).thenReturn(Optional.of(grant));
    when(promotions.campaign(3L))
        .thenReturn(
            Optional.of(
                new Campaign(
                    3L,
                    "시험",
                    "TESTCODE01",
                    NOW.minusSeconds(86_400),
                    NOW.plusSeconds(86_400L * 90),
                    3,
                    "ACTIVE",
                    null,
                    1L,
                    false)));
    when(queries.findFlatRateTerms(OFFICE)).thenReturn(Optional.empty());
    when(promotions.launchTerms(GRANT)).thenReturn(Optional.empty());
    when(prices.find(anyLong(), any()))
        .thenReturn(
            Optional.of(
                new PriceSelection(
                    new PriceScheduleRow(
                        1L, "2026-STANDARD", 39_900L, 10_000L, 5_000L, NOW, "GENERAL"),
                    false)));
  }

  private Long potentialPaidAmount() {
    return service.currentForOffice(OFFICE).orElseThrow().potentialPaidAmount();
  }

  private void members(int count) {
    when(context.billableMembers(OFFICE)).thenReturn(count);
  }

  private static LaunchTerms launch(String plan, long amount, int limit, int occupied) {
    return new LaunchTerms(plan, 1, amount, limit, occupied);
  }

  private static FlatRateTerms contract(String kind, String plan, long amount, int limit) {
    return new FlatRateTerms(
        UUID.randomUUID(), kind, plan, 1, limit, amount, amount / 11, 1000, "V1");
  }

  @Test
  void 신_요금제_프로_계약_사무소_3인은_구_가격표가_아니라_프로_월액_59000원이다() {
    members(3);
    when(promotions.launchTerms(GRANT)).thenReturn(Optional.of(launch("PRO", 59_000L, 3, 3)));

    assertThat(potentialPaidAmount()).isEqualTo(59_000L);
    verify(prices, never()).find(anyLong(), any());
  }

  @Test
  void 신_요금제_프로_계약_사무소_2인도_59000원이다() {
    members(2);
    when(promotions.launchTerms(GRANT)).thenReturn(Optional.of(launch("PRO", 59_000L, 3, 2)));

    assertThat(potentialPaidAmount()).isEqualTo(59_000L);
  }

  @Test
  void 신_요금제_개인_계약_사무소_1인은_39000원이다() {
    members(1);
    when(promotions.launchTerms(GRANT)).thenReturn(Optional.of(launch("PERSONAL", 39_000L, 1, 1)));

    assertThat(potentialPaidAmount()).isEqualTo(39_000L);
  }

  @Test
  void 정액_계약이_있으면_출시_체험_조건보다_계약_월액을_우선한다() {
    members(3);
    when(promotions.launchTerms(GRANT)).thenReturn(Optional.of(launch("PRO", 59_000L, 3, 3)));
    when(queries.findFlatRateTerms(OFFICE))
        .thenReturn(Optional.of(contract("LAUNCH_TRIAL_CONTINUATION", "BUSINESS", 79_000L, 5)));

    assertThat(potentialPaidAmount()).isEqualTo(79_000L);
    verify(prices, never()).find(anyLong(), any());
  }

  @Test
  void 출시_유료_프로모션_계약은_첫_달_할인액이_아니라_정상_월액을_보인다() {
    members(3);
    when(queries.findFlatRateTerms(OFFICE))
        .thenReturn(Optional.of(contract("LAUNCH_PAID_PROMOTION", "PRO", 59_000L, 3)));

    assertThat(potentialPaidAmount()).isEqualTo(59_000L);
  }

  @Test
  void 신_요금제_근거가_없는_사무소는_기존_구_가격표_계산_59900원을_유지한다() {
    members(3);

    assertThat(potentialPaidAmount()).isEqualTo(59_900L);
  }

  @Test
  void 신_요금제_근거가_없고_가격표도_없으면_금액은_비어_있다() {
    members(3);
    when(prices.find(anyLong(), any())).thenReturn(Optional.empty());

    assertThat(potentialPaidAmount()).isNull();
  }
}
