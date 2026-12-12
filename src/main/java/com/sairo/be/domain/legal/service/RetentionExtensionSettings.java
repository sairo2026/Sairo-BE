package com.sairo.be.domain.legal.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 확장 파기 대상(도입 문의, 선택 동의 증거, 철회·미사용 방문 선호)의 플래그와 한 번에 지울 행 수 상한이다. 플래그가 꺼져 있으면 이 대상들은 대상 수 0으로 보이고
 * 아무것도 지우지 않는다.
 */
@Profile("!migrate")
@Component
public class RetentionExtensionSettings {

  private final boolean enabled;
  private final long maxRowsPerRun;

  public RetentionExtensionSettings(
      @Value("${sairo.privacy.retention.extended-targets.enabled:false}") boolean enabled,
      @Value("${sairo.privacy.retention.max-rows-per-run:10000}") long maxRowsPerRun) {
    this.enabled = enabled;
    this.maxRowsPerRun = Math.max(1, maxRowsPerRun);
  }

  public boolean enabled() {
    return enabled;
  }

  public long maxRowsPerRun() {
    return maxRowsPerRun;
  }
}
