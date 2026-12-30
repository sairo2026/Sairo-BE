package com.sairo.be.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import jakarta.servlet.http.Cookie;
import java.util.List;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

public final class IssuedSession {

  private IssuedSession() {}

  public static void assertOwnedBy(
      MockMvc mockMvc, MvcResult issued, JsonNode access, int status, long userId)
      throws Exception {
    assertOwn(issued, access, status, userId);
    Cookie session = AuthFlowSupport.sessionCookie(issued);
    assertThat(session).isNotNull();
    for (String path : List.of("/api/auth/context", "/api/me")) {
      MvcResult own = mockMvc.perform(get(path).cookie(session)).andReturn();
      assertOwn(own, AuthFlowSupport.json(own), 200, userId);
    }
  }

  private static void assertOwn(MvcResult result, JsonNode body, int status, long userId) {
    assertThat(result.getResponse().getStatus()).isEqualTo(status);
    assertThat(result.getResponse().getHeader("Cache-Control")).contains("no-store");
    assertThat(body.get("userId").isIntegralNumber()).isTrue();
    assertThat(body.get("userId").longValue()).isEqualTo(userId);
  }
}
