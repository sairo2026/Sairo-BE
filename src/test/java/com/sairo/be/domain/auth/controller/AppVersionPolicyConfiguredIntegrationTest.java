package com.sairo.be.domain.auth.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.mobile.ios.min-supported-build=20",
      "sairo.mobile.ios.recommended-build=30",
      "sairo.mobile.ios.message=새 버전으로 업데이트해 주세요",
      "sairo.mobile.ios.store-url=https://store.example.com/app",
      "sairo.mobile.android.min-supported-build=5"
    })
class AppVersionPolicyConfiguredIntegrationTest extends AuthIntegrationTestBase {

  private static final String URL = "/api/public/app-version-policy";

  @Test
  void 설정한_정책대로_세_가지_상태를_돌려준다() throws Exception {
    mockMvc
        .perform(get(URL).param("platform", "IOS").param("build", "19"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UPDATE_REQUIRED"))
        .andExpect(jsonPath("$.minSupportedBuild").value(20))
        .andExpect(jsonPath("$.recommendedBuild").value(30))
        .andExpect(jsonPath("$.message").value("새 버전으로 업데이트해 주세요"))
        .andExpect(jsonPath("$.storeUrl").value("https://store.example.com/app"));
    mockMvc
        .perform(get(URL).param("platform", "IOS").param("build", "25"))
        .andExpect(jsonPath("$.status").value("UPDATE_RECOMMENDED"));
    mockMvc
        .perform(get(URL).param("platform", "IOS").param("build", "30"))
        .andExpect(jsonPath("$.status").value("SUPPORTED"))
        .andExpect(jsonPath("$.message").doesNotExist())
        .andExpect(jsonPath("$.storeUrl").value("https://store.example.com/app"));
  }

  @Test
  void 플랫폼마다_정책이_따로다() throws Exception {
    mockMvc
        .perform(get(URL).param("platform", "ANDROID").param("build", "4"))
        .andExpect(jsonPath("$.status").value("UPDATE_REQUIRED"))
        .andExpect(jsonPath("$.recommendedBuild").value(5))
        .andExpect(jsonPath("$.message").doesNotExist());
    mockMvc
        .perform(get(URL).param("platform", "ANDROID").param("build", "5"))
        .andExpect(jsonPath("$.status").value("SUPPORTED"));
  }
}
