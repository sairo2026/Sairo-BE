package com.sairo.be.domain.billing.entity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class BillingCustomerTest {

  private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");

  private static BillingCustomer replacedTwice() {
    BillingCustomer customer = BillingCustomer.open(1L, "customer-key", NOW, NOW.plusSeconds(600));
    customer.registerBillingKey("enc-a", "STUB", "1234", NOW);
    customer.registerBillingKey("enc-b", "STUB", "5678", NOW.plusSeconds(1));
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
    customer.registerBillingKey("enc-c", "STUB", "9012", NOW.plusSeconds(2));

    customer.forgetPreviousBillingKey("enc-a");

    assertThat(customer.getPreviousBillingKeyEncrypted()).isEqualTo("enc-b");
  }
}
