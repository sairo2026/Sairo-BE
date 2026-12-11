package com.sairo.be.global.port;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.global.port.PaymentGateway.ListedTransaction;
import com.sairo.be.global.port.PaymentGateway.PaymentResult;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGateway.TransactionSnapshot;
import com.sairo.be.global.port.PgRoute.Decision;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class PaymentGatewayRouterTest {

  private static final PgProvenance TEST =
      new PgProvenance(PgEnvironment.TEST, "test-mid", "test-ref");
  private static final PgProvenance LIVE =
      new PgProvenance(PgEnvironment.LIVE, "live-mid", "live-ref");

  private static PaymentGateway gateway(PgProvenance provenance) {
    PaymentGateway gateway = mock(PaymentGateway.class);
    when(gateway.provenance()).thenReturn(provenance);
    return gateway;
  }

  @Test
  void 새_결제수단은_TEST_자격증명으로만_만들고_LIVE는_명시적으로_켜야_쓴다() {
    PaymentGateway test = gateway(TEST);
    PaymentGateway live = gateway(LIVE);

    assertThat(new PaymentGatewayRouter(List.of(test, live), false).forNewPayment().gateway())
        .isSameAs(test);
    assertThat(new PaymentGatewayRouter(List.of(live), false).forNewPayment().decision())
        .isEqualTo(Decision.LIVE_NOT_ENABLED);
    PgRoute enabled = new PaymentGatewayRouter(List.of(test, live), true).forNewPayment();
    assertThat(enabled.gateway()).isSameAs(live);
    assertThat(enabled.provenance()).isEqualTo(LIVE);
  }

  @Test
  void 출처를_모르는_자격증명만_있으면_새_결제수단을_만들지_않는다() {
    PaymentGateway unknown = gateway(PgProvenance.UNKNOWN);
    PaymentGateway nullProvenance = mock(PaymentGateway.class);

    PgRoute route =
        new PaymentGatewayRouter(List.of(unknown, nullProvenance), true).forNewPayment();

    assertThat(route.isUsable()).isFalse();
    assertThat(route.decision()).isEqualTo(Decision.NO_CREDENTIAL);
  }

  @Test
  void 기록된_출처와_같은_상점의_자격증명으로만_보낸다() {
    PaymentGateway test = gateway(TEST);
    PaymentGateway live = gateway(LIVE);
    PaymentGatewayRouter router = new PaymentGatewayRouter(List.of(test, live), false);

    assertThat(router.forRecorded(TEST, PgAccess.REVERSE).gateway()).isSameAs(test);
    assertThat(router.forRecorded(LIVE, PgAccess.REVERSE).gateway()).isSameAs(live);
    assertThat(router.forRecorded(LIVE, PgAccess.READ).gateway()).isSameAs(live);
    assertThat(
            router
                .forRecorded(
                    new PgProvenance(PgEnvironment.TEST, "other-mid", "other-ref"), PgAccess.READ)
                .decision())
        .isEqualTo(Decision.MISMATCHED);
  }

  @Test
  void LIVE_결제수단의_새_청구는_LIVE_경로를_켜야_보낸다() {
    PaymentGatewayRouter router = new PaymentGatewayRouter(List.of(gateway(LIVE)), false);

    assertThat(router.forRecorded(LIVE, PgAccess.CHARGE).decision())
        .isEqualTo(Decision.LIVE_NOT_ENABLED);
    assertThat(
            new PaymentGatewayRouter(List.of(gateway(LIVE)), true)
                .forRecorded(LIVE, PgAccess.CHARGE)
                .isUsable())
        .isTrue();
  }

  @Test
  void 기록의_상점과_자격증명의_지문을_합쳐_새_시도의_출처로_쓴다() {
    PaymentGateway noMerchant = gateway(new PgProvenance(PgEnvironment.TEST, null, "test-ref"));
    PgProvenance recorded = new PgProvenance(PgEnvironment.TEST, "test-mid", "test-ref");

    PgRoute route =
        new PaymentGatewayRouter(List.of(noMerchant), false).forRecorded(recorded, PgAccess.CHARGE);

    assertThat(route.gateway()).isSameAs(noMerchant);
    assertThat(route.provenance()).isEqualTo(recorded);
  }

  @Test
  void 출처를_모르는_기존_자료는_다시_분류하지_않고_청구와_취소를_막는다() {
    PaymentGatewayRouter router = new PaymentGatewayRouter(List.of(gateway(TEST)), true);

    PgRoute charge = router.forRecorded(PgProvenance.UNKNOWN, PgAccess.CHARGE);
    PgRoute reverse = router.forRecorded(null, PgAccess.REVERSE);

    assertThat(charge.isUsable()).isFalse();
    assertThat(charge.needsNewPaymentMethod()).isTrue();
    assertThat(reverse.decision()).isEqualTo(Decision.LEGACY_UNVERIFIED);
    assertThat(charge.provenance()).isEqualTo(PgProvenance.UNKNOWN);
  }

  @Test
  void 출처를_모르는_기존_자료의_조회는_TEST로만_보내고_LIVE로는_보내지_않는다() {
    PaymentGateway test = gateway(TEST);
    PaymentGateway live = gateway(LIVE);

    PgRoute withTest =
        new PaymentGatewayRouter(List.of(test, live), true)
            .forRecorded(PgProvenance.UNKNOWN, PgAccess.READ);
    PgRoute liveOnly =
        new PaymentGatewayRouter(List.of(live), true)
            .forRecorded(PgProvenance.UNKNOWN, PgAccess.READ);

    assertThat(withTest.gateway()).isSameAs(test);
    assertThat(withTest.isLegacyRead()).isTrue();
    assertThat(withTest.provenance()).isEqualTo(PgProvenance.UNKNOWN);
    assertThat(liveOnly.isUsable()).isFalse();
  }

  @Test
  void 출처를_모르는_기존_결제의_조회는_승인이_확인된_결과만_확정에_쓴다() {
    PaymentGateway test = gateway(TEST);
    when(test.inquire("legacy-1"))
        .thenReturn(new PaymentResult(PaymentStatus.FAILED, null, PaymentGateway.ORDER_NOT_FOUND));
    when(test.inquire("legacy-2"))
        .thenReturn(new PaymentResult(PaymentStatus.SUCCEEDED, "pay-2", null));
    when(test.lookup("legacy-1"))
        .thenReturn(new TransactionSnapshot(PaymentStatus.FAILED, null, null));
    PaymentGatewayRouter router = new PaymentGatewayRouter(List.of(test), false);

    assertThat(router.inquire("legacy-1", PgProvenance.UNKNOWN).status())
        .isEqualTo(PaymentStatus.VERIFYING);
    assertThat(router.inquire("legacy-2", PgProvenance.UNKNOWN).status())
        .isEqualTo(PaymentStatus.SUCCEEDED);
    assertThat(router.lookup("legacy-1", PgProvenance.UNKNOWN).status())
        .isEqualTo(PaymentStatus.VERIFYING);
  }

  @Test
  void 출처가_확인된_결제의_조회_실패는_그대로_확정에_쓴다() {
    PaymentGateway test = gateway(TEST);
    when(test.inquire("order-1"))
        .thenReturn(new PaymentResult(PaymentStatus.FAILED, null, PaymentGateway.ORDER_NOT_FOUND));

    PaymentResult result = new PaymentGatewayRouter(List.of(test), false).inquire("order-1", TEST);

    assertThat(result.status()).isEqualTo(PaymentStatus.FAILED);
  }

  @Test
  void 기대_승인액을_알면_금액을_함께_보내는_조회를_쓰고_모르면_기존_조회를_쓴다() {
    PaymentGateway test = gateway(TEST);
    when(test.inquire("order-1", 39_900L))
        .thenReturn(new PaymentResult(PaymentStatus.VERIFYING, "pay-1", null));
    when(test.inquire("order-2"))
        .thenReturn(new PaymentResult(PaymentStatus.SUCCEEDED, "pay-2", null));
    PaymentGatewayRouter router = new PaymentGatewayRouter(List.of(test), false);

    assertThat(router.inquire("order-1", TEST, 39_900L).status())
        .isEqualTo(PaymentStatus.VERIFYING);
    assertThat(router.inquire("order-2", TEST, null).status()).isEqualTo(PaymentStatus.SUCCEEDED);
    verify(test, never()).inquire("order-1");
  }

  @Test
  void 맞는_자격증명이_없으면_조회를_보내지_않고_확인_중으로_둔다() {
    PaymentGateway test = gateway(TEST);
    PaymentGatewayRouter router = new PaymentGatewayRouter(List.of(test), false);

    assertThat(router.inquire("order-live", LIVE).status()).isEqualTo(PaymentStatus.VERIFYING);
    assertThat(router.lookup("order-live", LIVE).status()).isEqualTo(PaymentStatus.VERIFYING);
    verify(test, never()).inquire(any());
    verify(test, never()).lookup(any());
  }

  @Test
  void 조회_응답의_상점이_기록과_다르면_확정하지_않는다() {
    PaymentGateway test = gateway(TEST);
    when(test.inquire("order-1"))
        .thenReturn(
            new PaymentResult(PaymentStatus.SUCCEEDED, "pay-1", null, null, "someone-else"));

    PaymentResult result = new PaymentGatewayRouter(List.of(test), false).inquire("order-1", TEST);

    assertThat(result.status()).isEqualTo(PaymentStatus.VERIFYING);
  }

  @Test
  void 거래_목록은_자격증명마다_모으고_아무도_지원하지_않으면_null이다() {
    Instant from = Instant.parse("2026-12-01T00:00:00Z");
    Instant to = from.plusSeconds(86_400);
    PaymentGateway test = gateway(TEST);
    PaymentGateway live = gateway(LIVE);
    ListedTransaction listed = new ListedTransaction("SAIRO-1", "DONE", 1000, "tx-1", from);
    when(test.listTransactions(from, to)).thenReturn(List.of(listed));
    when(live.listTransactions(from, to)).thenReturn(null);

    assertThat(new PaymentGatewayRouter(List.of(test, live), false).listTransactions(from, to))
        .containsExactly(listed);
    assertThat(new PaymentGatewayRouter(List.of(live), false).listTransactions(from, to)).isNull();
  }

  @Test
  void 거래_목록_조회가_실패하면_일부만_돌려주지_않는다() {
    Instant from = Instant.parse("2026-12-01T00:00:00Z");
    PaymentGateway test = gateway(TEST);
    PaymentGateway live = gateway(LIVE);
    when(test.listTransactions(any(), any())).thenReturn(List.of());
    when(live.listTransactions(any(), any())).thenThrow(new IllegalStateException("down"));

    assertThatThrownBy(
            () ->
                new PaymentGatewayRouter(List.of(test, live), false)
                    .listTransactions(from, from.plusSeconds(60)))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void 운영에서는_TEST_자격증명으로_새_결제수단을_만들지_않는다() {
    PaymentGateway test = gateway(TEST);
    PaymentGateway live = gateway(LIVE);

    PgRoute testOnly = new PaymentGatewayRouter(List.of(test), false, true).forNewPayment();
    assertThat(testOnly.isUsable()).isFalse();
    assertThat(testOnly.decision()).isEqualTo(Decision.TEST_NOT_ALLOWED);
    assertThat(testOnly.provenance()).isEqualTo(PgProvenance.UNKNOWN);
    assertThat(new PaymentGatewayRouter(List.of(test), true, true).forNewPayment().decision())
        .isEqualTo(Decision.TEST_NOT_ALLOWED);
    assertThat(
            new PaymentGatewayRouter(List.of(test, live), false, true).forNewPayment().decision())
        .isEqualTo(Decision.LIVE_NOT_ENABLED);
    assertThat(new PaymentGatewayRouter(List.of(test, live), true, true).forNewPayment().gateway())
        .isSameAs(live);
  }

  @Test
  void 운영에서는_TEST_출처_기록으로_청구하지_않고_조회와_취소는_보낸다() {
    PaymentGateway test = gateway(TEST);
    PaymentGateway live = gateway(LIVE);
    PaymentGatewayRouter router = new PaymentGatewayRouter(List.of(test, live), true, true);

    PgRoute charge = router.forRecorded(TEST, PgAccess.CHARGE);
    assertThat(charge.isUsable()).isFalse();
    assertThat(charge.decision()).isEqualTo(Decision.MISMATCHED);
    assertThat(charge.needsNewPaymentMethod()).isTrue();
    assertThat(router.forRecorded(TEST, PgAccess.READ).gateway()).isSameAs(test);
    assertThat(router.forRecorded(TEST, PgAccess.REVERSE).gateway()).isSameAs(test);
    assertThat(router.forRecorded(LIVE, PgAccess.CHARGE).gateway()).isSameAs(live);

    PgRoute noLivePath =
        new PaymentGatewayRouter(List.of(test, live), false, true)
            .forRecorded(TEST, PgAccess.CHARGE);
    assertThat(noLivePath.decision()).isEqualTo(Decision.TEST_NOT_ALLOWED);
    assertThat(noLivePath.needsNewPaymentMethod()).isFalse();
  }

  @Test
  void 운영에서_TEST_출처_기록의_주문_조회는_막지_않는다() {
    PaymentGateway test = gateway(TEST);
    when(test.inquire("order-1"))
        .thenReturn(new PaymentResult(PaymentStatus.SUCCEEDED, "pay-1", null));
    when(test.lookup("order-1"))
        .thenReturn(new TransactionSnapshot(PaymentStatus.SUCCEEDED, null, null));
    PaymentGatewayRouter router = new PaymentGatewayRouter(List.of(test), false, true);

    assertThat(router.inquire("order-1", TEST).status()).isEqualTo(PaymentStatus.SUCCEEDED);
    assertThat(router.lookup("order-1", TEST).status()).isEqualTo(PaymentStatus.SUCCEEDED);
  }

  @Test
  void 운영이_아니면_TEST_자격증명으로_결제수단을_만들고_청구한다() {
    PaymentGateway test = gateway(TEST);
    PaymentGatewayRouter router = new PaymentGatewayRouter(List.of(test), false, false);

    assertThat(router.forNewPayment().gateway()).isSameAs(test);
    assertThat(router.forRecorded(TEST, PgAccess.CHARGE).gateway()).isSameAs(test);
  }
}
