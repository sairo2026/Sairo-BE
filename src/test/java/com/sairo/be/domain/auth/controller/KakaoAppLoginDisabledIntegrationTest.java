package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.sairo.be.domain.auth.repository.AppLoginCodeRepository;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;

@IntegrationTest
class KakaoAppLoginDisabledIntegrationTest extends AuthIntegrationTestBase {

  @Autowired private AppLoginCodeRepository codeRepository;

  @Test
  void 이미_발급된_코드도_허용_목록이_비어_있으면_교환되지_않고_세션을_주지_않는다() throws Exception {
    String verifier = "v".repeat(43);
    String challenge =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                MessageDigest.getInstance("SHA-256")
                    .digest(verifier.getBytes(StandardCharsets.US_ASCII)));
    String code = "k".repeat(43);
    codeRepository.save(code, 1L, 0L, challenge, Duration.ofSeconds(60));

    MvcResult result =
        assertError(
                mockMvc.perform(
                    jsonPost(
                        "/api/auth/app-session",
                        "{\"code\":\"" + code + "\",\"codeVerifier\":\"" + verifier + "\"}")),
                ErrorCode.APP_LOGIN_CODE_INVALID)
            .andReturn();

    assertThat(com.sairo.be.support.AuthFlowSupport.sessionCookie(result)).isNull();
  }

  @Test
  void 허용_목록이_비어_있으면_앱_로그인_시작은_403이다() throws Exception {
    assertError(
        mockMvc.perform(
            get("/api/auth/kakao/start")
                .param("client", "app")
                .param("codeChallenge", "A".repeat(43))
                .param("appRedirect", "sairo-test://auth/kakao")),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(redisTemplate.keys("sairo:oauth-state:*")).isEmpty();
  }

  @Test
  void 허용_목록이_비어_있어도_교환은_같은_401이다() throws Exception {
    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/auth/app-session",
                "{\"code\":\""
                    + "a".repeat(43)
                    + "\",\"codeVerifier\":\""
                    + "v".repeat(43)
                    + "\"}")),
        ErrorCode.APP_LOGIN_CODE_INVALID);
  }

  @Test
  void 웹_카카오_시작은_그대로_동작한다() throws Exception {
    MvcResult result = mockMvc.perform(get("/api/auth/kakao/start")).andReturn();

    assertThat(result.getResponse().getStatus()).isEqualTo(302);
    assertThat(result.getResponse().getHeader("Location")).contains("state=");
  }
}
