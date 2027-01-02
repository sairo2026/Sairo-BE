package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.State;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.support.IntegrationTest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

@IntegrationTest
@Import(OneMonthContractIntegrationTest.OffsetClockConfig.class)
class OneMonthContractApprovalTimeIntegrationTest extends OneMonthContractIntegrationTest {

  @Override
  Instant pay(Owner office) {
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    directPayment.firstPayment(office.principal(), firstPaymentRequest(office));
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    var invoice = invoices(office).getLast();
    Instant issued = instant(invoice, "billing_period_start");
    Instant approved = issued.plusSeconds(90).truncatedTo(ChronoUnit.SECONDS);
    offsetClock.moveTo(issued.plusSeconds(600));
    paymentGateway.resolve(
        paymentGateway.charges().getLast().orderId(), PaymentStatus.SUCCEEDED, approved);
    assertThat(chargeService.reconcile((Long) invoice.get("id"))).isPresent();
    assertThat(state(office)).isEqualTo(State.PAID_PERIOD);
    return approved;
  }

  @Test
  void aPaymentSentOnTheLastNightOfJanuaryAndApprovedInFebruaryFollowsTheFirstOfEachMonth() {
    Paid paid = paidOn("01-31T23:59:00+09:00", PlanCode.PRO);
    Owner office = paid.office();
    int year = paid.startsAt().getYear();
    assertThat(day(instant(invoices(office).getFirst(), "billing_period_start")))
        .isEqualTo(LocalDate.of(year, 1, 31));
    assertThat(day(paid.startsAt().toInstant())).isEqualTo(LocalDate.of(year, 2, 1));
    assertThat(day(paid.paidEnd())).isEqualTo(LocalDate.of(year, 3, 1));
    assertThat(day(periodEnd(office))).isEqualTo(LocalDate.of(year, 4, 1));
    assertThat(periodEnd(office)).isEqualTo(paid.freeEnd());

    offsetClock.moveTo(paid.freeEnd().minus(7, ChronoUnit.DAYS));
    agree(office);
    runJobsAt(paid.freeEnd().minusSeconds(60));
    assertThat(amounts()).containsExactly(29500L);
    runJobsAt(paid.freeEnd());
    assertThat(amounts()).containsExactly(29500L, 59000L);
    assertThat(day(periodEnd(office))).isEqualTo(LocalDate.of(year, 5, 1));
  }
}
