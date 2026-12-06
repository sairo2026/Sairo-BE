package com.sairo.be.demo.service;

import com.sairo.be.global.support.HmacSupport;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

public final class DemoLoginTokens {

  public static final int MIN_TOKEN_LENGTH = 20;
  private static final String ABSENT = HmacSupport.sha256Hex("sairo-demo-absent-persona");

  private final Map<DemoPersona, String> hashes;

  private DemoLoginTokens(Map<DemoPersona, String> hashes) {
    this.hashes = Collections.unmodifiableMap(hashes);
  }

  public static DemoLoginTokens parse(String raw) {
    Map<DemoPersona, String> hashes = new EnumMap<>(DemoPersona.class);
    if (raw == null || raw.isBlank()) {
      return new DemoLoginTokens(hashes);
    }
    for (String entry : raw.split("[,;\s]+")) {
      if (entry.isBlank()) {
        continue;
      }
      int separator = entry.indexOf('=');
      if (separator <= 0) {
        throw new IllegalStateException("SAIRO_DEMO_LOGIN_TOKENS 항목은 persona=토큰 형식이어야 합니다.");
      }
      String personaId = entry.substring(0, separator).strip();
      String token = entry.substring(separator + 1).strip();
      DemoPersona persona =
          DemoPersona.find(personaId)
              .orElseThrow(() -> new IllegalStateException("알 수 없는 시연 persona입니다: " + personaId));
      if (token.length() < MIN_TOKEN_LENGTH) {
        throw new IllegalStateException(
            "시연 로그인 토큰은 " + MIN_TOKEN_LENGTH + "자 이상이어야 합니다: " + personaId);
      }
      if (hashes.put(persona, HmacSupport.sha256Hex(token)) != null) {
        throw new IllegalStateException("시연 persona 토큰이 두 번 적혔습니다: " + personaId);
      }
    }
    return new DemoLoginTokens(hashes);
  }

  public boolean isConfigured() {
    return !hashes.isEmpty();
  }

  public Optional<DemoPersona> verify(String personaId, String token) {
    Optional<DemoPersona> persona = DemoPersona.find(personaId);
    String expected = persona.map(hashes::get).orElse(null);
    String given = HmacSupport.sha256Hex(token == null ? "" : token);
    boolean matched = HmacSupport.constantTimeEquals(expected == null ? ABSENT : expected, given);
    return matched && expected != null ? persona : Optional.empty();
  }
}
