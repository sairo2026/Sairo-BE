package com.sairo.be.domain.ops.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class OperatorTrustedDeviceAgentTest {

  private static final String CHROME_131 =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko)"
          + " Chrome/131.0.6778.86 Safari/537.36";
  private static final String CHROME_132 =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko)"
          + " Chrome/132.0.6834.83 Safari/537.36";
  private static final String FIREFOX =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0";
  private static final String MAC_SAFARI =
      "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko)"
          + " Version/18.1 Safari/605.1.15";

  @Test
  void browserAutoUpdateKeepsTheSameDeviceContext() {
    assertThat(OperatorTrustedDeviceService.agentHash(CHROME_132))
        .isEqualTo(OperatorTrustedDeviceService.agentHash(CHROME_131));
  }

  @Test
  void differentBrowserOrOperatingSystemIsADifferentContext() {
    String chrome = OperatorTrustedDeviceService.agentHash(CHROME_131);
    assertThat(OperatorTrustedDeviceService.agentHash(FIREFOX)).isNotEqualTo(chrome);
    assertThat(OperatorTrustedDeviceService.agentHash(MAC_SAFARI)).isNotEqualTo(chrome);
    assertThat(OperatorTrustedDeviceService.agentHash("New browser"))
        .isNotEqualTo(OperatorTrustedDeviceService.agentHash("Browser integration fixture"));
  }

  @Test
  void missingAgentIsStable() {
    assertThat(OperatorTrustedDeviceService.normalizeAgent(null)).isEmpty();
    assertThat(OperatorTrustedDeviceService.agentHash(null))
        .isEqualTo(OperatorTrustedDeviceService.agentHash(""));
  }
}
