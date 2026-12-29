package com.sairo.be.global.port.prod;

import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.services.pinpointsmsvoicev2.PinpointSmsVoiceV2Client;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.sesv2.SesV2Client;

@Configuration
@Profile("prod")
class ProductionPortConfig {
  @Bean
  @ConditionalOnProperty(
      name = "sairo.delivery.mail.provider",
      havingValue = "ses",
      matchIfMissing = true)
  SesV2Client sesV2Client() {
    return SesV2Client.builder().overrideConfiguration(sesOverrides()).build();
  }

  static ClientOverrideConfiguration sesOverrides() {
    return ClientOverrideConfiguration.builder()
        .apiCallTimeout(Duration.ofSeconds(10))
        .retryStrategy(AwsRetryStrategy.doNotRetry())
        .build();
  }

  @Bean
  @ConditionalOnProperty(name = "sairo.delivery.sms.provider", havingValue = "aws")
  PinpointSmsVoiceV2Client smsClient() {
    return PinpointSmsVoiceV2Client.builder()
        .overrideConfiguration(override -> override.apiCallTimeout(Duration.ofSeconds(10)))
        .build();
  }

  @Bean
  S3Client s3Client() {
    return S3Client.create();
  }

  @Bean
  S3Presigner s3Presigner() {
    return S3Presigner.create();
  }
}
