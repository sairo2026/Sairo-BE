package com.sairo.be.global.config;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "sairo.billing")
public record BillingProperties(
    int vatRateBp,
    Duration customerKeyTtl,
    boolean chargingStarted,
    String keyEncryptionSecret,
    String pricingImageUrl,
    List<String> blockedCardIssuers) {

  public BillingProperties {
    blockedCardIssuers =
        blockedCardIssuers == null
            ? List.of()
            : blockedCardIssuers.stream()
                .filter(value -> value != null && !value.isBlank())
                .map(value -> value.trim().toUpperCase(Locale.ROOT))
                .distinct()
                .toList();
  }

  @Override
  public String toString() {
    return "BillingProperties[***]";
  }

  /** 아직 카드사 승인이 끝나지 않아 등록을 막는 카드사인지 본다. 카드사 코드 또는 이름을 대소문자 구분 없이 비교한다. */
  public boolean isCardIssuerBlocked(String cardIssuer) {
    return cardIssuer != null
        && !cardIssuer.isBlank()
        && blockedCardIssuers.contains(cardIssuer.trim().toUpperCase(Locale.ROOT));
  }
}
