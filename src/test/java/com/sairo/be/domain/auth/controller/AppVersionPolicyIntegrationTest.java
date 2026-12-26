package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;

@IntegrationTest
class AppVersionPolicyIntegrationTest extends AuthIntegrationTestBase {

  private static final String URL = "/api/public/app-version-policy";

  @Test
  void 정책이_없으면_로그인_없이도_항상_지원이다() throws Exception {
    mockMvc
        .perform(get(URL).param("platform", "IOS").param("build", "1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUPPORTED"))
        .andExpect(jsonPath("$.minSupportedBuild").value(0))
        .andExpect(jsonPath("$.recommendedBuild").value(0))
        .andExpect(jsonPath("$.message").doesNotExist())
        .andExpect(jsonPath("$.storeUrl").doesNotExist())
        .andExpect(header().string("Cache-Control", "no-store"));
    mockMvc
        .perform(get(URL).param("platform", "ANDROID").param("build", "0"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUPPORTED"));
  }

  @Test
  void 잘못된_입력은_400이다() throws Exception {
    for (String[] params :
        new String[][] {
          {"platform", "ios", "build", "1"},
          {"platform", "WEB", "build", "1"},
          {"platform", "IOS", "build", "-1"},
          {"platform", "IOS", "build", "1.5"},
          {"platform", "IOS", "build", "99999999999"},
          {"platform", "IOS", "build", "abc"},
          {"platform", "IOS"},
          {"build", "1"},
          {}
        }) {
      var request = get(URL);
      for (int i = 0; i < params.length; i += 2) {
        request.param(params[i], params[i + 1]);
      }
      assertError(mockMvc.perform(request), ErrorCode.INVALID_REQUEST);
    }
  }

  @Test
  void 요청이_한도를_넘으면_429다() throws Exception {
    for (int i = 0; i < 60; i++) {
      mockMvc
          .perform(get(URL).param("platform", "IOS").param("build", "1"))
          .andExpect(status().isOk());
    }

    var blocked =
        mockMvc.perform(get(URL).param("platform", "IOS").param("build", "1")).andReturn();

    assertThat(blocked.getResponse().getStatus()).isEqualTo(429);
    assertThat(blocked.getResponse().getHeader("Retry-After")).isNotNull();
  }
}
