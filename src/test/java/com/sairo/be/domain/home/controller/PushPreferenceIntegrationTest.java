package com.sairo.be.domain.home.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = {"sairo.push.enabled=true", "sairo.push.audience=ALL"})
class PushPreferenceIntegrationTest extends PropertyIntegrationTestBase {

  private static final String PREFERENCES = "/api/me/push-preferences";

  @Test
  void 수신_설정은_선택_묶음만_바꾸고_사람마다_따로_둔다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.AGENT));
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.AGENT));
    mockMvc
        .perform(authedGet(PREFERENCES, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.categories.length()").value(5))
        .andExpect(jsonPath("$.categories.VISIT").value(true))
        .andExpect(jsonPath("$.mandatory[0]").value("OFFICE"));

    mockMvc
        .perform(jsonPutAs(PREFERENCES, "{\"categories\":{\"VISIT\":false}}", cookie, null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.categories.VISIT").value(false))
        .andExpect(jsonPath("$.categories.CONTRACT").value(true));
    mockMvc
        .perform(authedGet(PREFERENCES, other))
        .andExpect(jsonPath("$.categories.VISIT").value(true));

    for (String invalid :
        List.of(
            "{\"categories\":{\"DATA\":false,\"BILLING\":false}}",
            "{\"categories\":{\"NOPE\":true}}",
            "{\"categories\":{\"DATA\":null}}",
            "{\"categories\":{}}",
            "{}")) {
      assertError(
          mockMvc.perform(jsonPutAs(PREFERENCES, invalid, cookie, null)),
          ErrorCode.INVALID_REQUEST);
    }
    mockMvc
        .perform(authedGet(PREFERENCES, cookie))
        .andExpect(jsonPath("$.categories.DATA").value(true));
  }
}
