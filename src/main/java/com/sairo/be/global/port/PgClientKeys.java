package com.sairo.be.global.port;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 카드 등록창에 쓰는 토스 공개 클라이언트 키(client key)를 결제 환경별로 보관한다. 공개 키라 응답에 담아도 되지만 비밀 키와 보안 키는 여기에 두지 않는다.
 * 라우터가 고른 환경의 키만 내려 서버 스위치 하나로 프런트의 키가 함께 바뀌게 한다.
 */
@Profile("!migrate")
@Component
public class PgClientKeys {

  private final String testKey;
  private final String liveKey;

  public PgClientKeys(
      @Value("${sairo.toss.client-key:}") String testKey,
      @Value("${sairo.toss.live-client-key:}") String liveKey) {
    this.testKey = normalize(testKey, "test_ck_");
    this.liveKey = normalize(liveKey, "live_ck_");
  }

  /** 해당 환경의 공개 키. 설정되지 않았으면 null이다. */
  public String forEnvironment(PgEnvironment environment) {
    return environment == PgEnvironment.LIVE ? liveKey : testKey;
  }

  private static String normalize(String value, String prefix) {
    String trimmed = value == null ? "" : value.trim();
    return trimmed.startsWith(prefix) && trimmed.matches("[A-Za-z0-9_-]+") ? trimmed : null;
  }
}
