package com.sairo.be.global.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class TrustedOriginPolicyTest {

  private final TrustedOriginPolicy policy =
      new TrustedOriginPolicy(
          "https://app.sairo.agency", List.of(" https://preview.sairo.agency:8443 "));

  private static MockHttpServletRequest request(String origin, String referer) {
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/public/x");
    if (origin != null) {
      request.addHeader("Origin", origin);
    }
    if (referer != null) {
      request.addHeader("Referer", referer);
    }
    return request;
  }

  private void assertRejected(String origin, String referer) {
    assertThatThrownBy(() -> policy.requireTrustedOrigin(request(origin, referer)))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN));
  }

  @Test
  void 허용한_프런트엔드_출처와_서버_간_호출은_통과한다() {
    assertThatCode(() -> policy.requireTrustedOrigin(request("https://app.sairo.agency", null)))
        .doesNotThrowAnyException();
    assertThatCode(() -> policy.requireTrustedOrigin(request("https://APP.sairo.agency:443", null)))
        .doesNotThrowAnyException();
    assertThatCode(
            () ->
                policy.requireTrustedOrigin(
                    request(null, "https://app.sairo.agency/approver/verify?x=1")))
        .doesNotThrowAnyException();
    assertThatCode(
            () -> policy.requireTrustedOrigin(request("https://preview.sairo.agency:8443", null)))
        .doesNotThrowAnyException();
    assertThatCode(() -> policy.requireTrustedOrigin(request(null, null)))
        .doesNotThrowAnyException();
  }

  @Test
  void 다른_출처와_형식이_이상한_헤더는_거절한다() {
    assertRejected("https://evil.example", null);
    assertRejected("https://app.sairo.agency.evil.example", null);
    assertRejected("http://app.sairo.agency", null);
    assertRejected("https://app.sairo.agency:8443", null);
    assertRejected("null", null);
    assertRejected("", null);
    assertRejected("https://app.sairo.agency@evil.example", null);
    assertRejected(null, "https://evil.example/app.sairo.agency");
    assertRejected(null, "not a url");
  }

  @Test
  void Origin이_있으면_Referer보다_우선한다() {
    assertRejected("https://evil.example", "https://app.sairo.agency/");
    assertThatCode(
            () ->
                policy.requireTrustedOrigin(
                    request("https://app.sairo.agency", "https://evil.example/")))
        .doesNotThrowAnyException();
  }
}
