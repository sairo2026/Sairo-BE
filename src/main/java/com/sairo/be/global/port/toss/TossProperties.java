package com.sairo.be.global.port.toss;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "sairo.toss")
public record TossProperties(
    String secretKey,
    String baseUrl,
    Duration connectTimeout,
    Duration requestTimeout,
    Duration approvalTimeout,
    String merchantId) {

  @Override
  public String toString() {
    return "TossProperties[***]";
  }
}
