package com.sairo.be.domain.billing.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class BillingCustomerTest {

  private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");

  private static BillingCustomer replacedTwice() {
    BillingCustomer customer = BillingCustomer.open(1L, "customer-key", NOW, NOW.plusSeconds(600));
    customer.registerBillingKey("enc-a", "STUB", "1234", NOW, StubPaymentGateway.PROVENANCE);
    customer.registerBillingKey(
        "enc-b", "STUB", "5678", NOW.plusSeconds(1), StubPaymentGateway.PROVENANCE);
    return customer;
  }

  @Test
  void 결제대행사에서_지운_이전_키면_암호문을_비우고_교체_시각은_남긴다() {
    BillingCustomer customer = replacedTwice();

    customer.forgetPreviousBillingKey("enc-a");

    assertThat(customer.getPreviousBillingKeyEncrypted()).isNull();
    assertThat(customer.getReplacedAt()).isEqualTo(NOW.plusSeconds(1));
    assertThat(customer.getBillingKeyEncrypted()).isEqualTo("enc-b");
  }

  @Test
  void 그사이_다른_교체로_이전_키가_바뀌었으면_아직_지우지_않은_키를_남긴다() {
    BillingCustomer customer = replacedTwice();
    customer.registerBillingKey(
        "enc-c", "STUB", "9012", NOW.plusSeconds(2), StubPaymentGateway.PROVENANCE);

    customer.forgetPreviousBillingKey("enc-a");

    assertThat(customer.getPreviousBillingKeyEncrypted()).isEqualTo("enc-b");
  }

  @Test
  void 출처를_기록하기_전에_등록된_키는_UNKNOWN이다() {
    BillingCustomer customer = BillingCustomer.open(1L, "customer-key", NOW, NOW.plusSeconds(600));

    assertThat(customer.billingKeyProvenance()).isEqualTo(PgProvenance.UNKNOWN);
  }

  @Test
  void 새_빌링키는_출처_없이_등록하지_않는다() {
    BillingCustomer customer = BillingCustomer.open(1L, "customer-key", NOW, NOW.plusSeconds(600));

    assertThatThrownBy(
            () -> customer.registerBillingKey("enc-a", "STUB", "1234", NOW, PgProvenance.UNKNOWN))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(customer.hasBillingKey()).isFalse();
  }

  @Test
  void 빌링키를_지우면_출처도_키와_함께_비운다() {
    BillingCustomer customer = replacedTwice();
    assertThat(customer.billingKeyProvenance()).isEqualTo(StubPaymentGateway.PROVENANCE);

    customer.clearBillingKey(NOW.plusSeconds(3));

    assertThat(customer.billingKeyProvenance()).isEqualTo(PgProvenance.UNKNOWN);
  }
}
