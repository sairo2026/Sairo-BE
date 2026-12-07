package com.sairo.be.global.port.toss;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import tools.jackson.databind.ObjectMapper;

/** LIVE 키가 설정된 경우에만 LIVE 게이트웨이를 하나 더 등록한다. TEST 게이트웨이와는 별개의 빈이며 라우터가 결제 출처로 고른다. */
@Profile("!migrate")
@Configuration
public class TossLiveGatewayConfig {

  @Bean
  @ConditionalOnExpression("'${sairo.toss.live-secret-key:}'.trim() != ''")
  public TossPaymentGateway tossLivePaymentGateway(
      @Value("${sairo.toss.live-secret-key:}") String secretKey,
      @Value("${sairo.toss.live-merchant-id:}") String merchantId,
      @Value("${sairo.toss.base-url:https://api.tosspayments.com}") String baseUrl,
      ObjectMapper objectMapper) {
    return TossPaymentGateway.live(
        new TossProperties(
            secretKey.trim(),
            baseUrl,
            Duration.ofSeconds(5),
            Duration.ofSeconds(15),
            Duration.ofSeconds(65),
            merchantId.trim()),
        objectMapper);
  }
}
