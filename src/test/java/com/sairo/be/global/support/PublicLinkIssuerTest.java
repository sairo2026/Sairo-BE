package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PublicLinkIssuerTest {
  @ParameterizedTest
  @ValueSource(strings = {"/visit-responses", "/approver"})
  void 공유_링크의_토큰을_fragment로_전환할_수_있다(String page) {
    var generator = new PublicLinkTokenGenerator(new PublicLinkProperties("test-secret"));
    var enabled = new PublicLinkIssuer(generator, "https://example.test", true);
    var disabled = new PublicLinkIssuer(generator, "https://example.test", false);
    Instant issuedAt = Instant.parse("2026-12-13T04:00:00Z");
    var secure = enabled.issue(17L, issuedAt, page);
    var legacy = disabled.issue(17L, issuedAt, page);

    URI uri = URI.create(secure.url());
    assertThat(uri.getPath()).isEqualTo(page);
    assertThat(uri.getRawQuery()).isNull();
    assertThat(uri.getRawFragment()).isEqualTo(secure.token());
    assertThat(legacy.url()).endsWith(page + "/" + secure.token());
    assertThat(legacy.tokenHash()).isEqualTo(secure.tokenHash());
    assertThat(secure.toString()).doesNotContain(secure.token(), secure.tokenHash());
  }
}
