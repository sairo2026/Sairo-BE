package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

@IntegrationTest
class KakaoAppLoginDisabledIntegrationTest extends AuthIntegrationTestBase {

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
