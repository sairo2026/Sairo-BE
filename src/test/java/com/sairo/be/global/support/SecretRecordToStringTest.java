package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.auth.service.KakaoProperties;
import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.port.PaymentGateway.BillingKeyResult;
import com.sairo.be.global.port.PaymentGateway.ChargeCommand;
import com.sairo.be.global.port.toss.TossProperties;
import com.sairo.be.global.security.SecurityProperties;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class SecretRecordToStringTest {

  private static final String SECRET = "synthetic-secret-value-123";

  @Test
  void 비밀을_담은_설정과_결제_레코드는_문자열로_바꿔도_비밀을_담지_않는다() {
    List<Object> records =
        List.of(
            new SecurityProperties(SECRET, SECRET, SECRET, 1, SECRET, SECRET),
            new PublicLinkProperties(SECRET),
            new TossProperties(
                SECRET,
                "https://example.invalid",
                Duration.ZERO,
                Duration.ZERO,
                Duration.ZERO,
                SECRET),
            new BillingProperties(1000, Duration.ZERO, false, SECRET, null, List.of()),
            new KakaoProperties(
                SECRET, SECRET, SECRET, SECRET, SECRET, SECRET, SECRET, SECRET, SECRET),
            new BillingKeyResult(SECRET, "KB", "1234"),
            new ChargeCommand(SECRET, SECRET, "order-1", 1000L, "name", SECRET));

    for (Object value : records) {
      assertThat(value.toString()).doesNotContain(SECRET);
    }
  }

  @Test
  void 로그_문장의_결제_키_값은_가린다() {
    assertThat(LogMasking.maskSensitive("charge failed billingKey=abc123 orderId=o1"))
        .isEqualTo("charge failed billingKey=*** orderId=o1");
    assertThat(LogMasking.maskSensitive("confirm authKey=abc123&x=1"))
        .isEqualTo("confirm authKey=***&x=1");
    assertThat(LogMasking.maskSensitive("cancel paymentKey=pk_abc123 reason=x"))
        .isEqualTo("cancel paymentKey=*** reason=x");
    assertThat(LogMasking.maskSensitive("secretKey=sk_live_1")).isEqualTo("secretKey=***");
  }
}
