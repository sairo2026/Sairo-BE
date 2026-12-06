package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ApproverAccountTestBase;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@IntegrationTest
class ApproverAuthOriginIntegrationTest extends ApproverAccountTestBase {

  private ResultActions verifyWithHeaders(String code, String token, Map<String, String> headers)
      throws Exception {
    String body =
        "{\"purpose\":\"CLAIM\",\"phone\":\""
            + PHONE
            + "\",\"code\":\""
            + code
            + "\",\"linkToken\":\""
            + token
            + "\",\"acknowledgedNoticeVersion\":\""
            + NOTICE_VERSION
            + "\"}";
    MockHttpServletRequestBuilder builder =
        post("/api/public/approver-auth/verify")
            .contentType(MediaType.APPLICATION_JSON)
            .content(body);
    headers.forEach(builder::header);
    return mockMvc.perform(AuthFlowSupport.withCsrf(builder));
  }

  @Test
  void 허용하지_않은_출처의_인증번호_확인은_거절하고_인증번호는_그대로_쓸_수_있다() throws Exception {
    RequestFixture f = requestFixture();
    String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());
    sendOtp("CLAIM", PHONE, token, null).andExpect(status().isOk());
    String code = flow.lastSmsCode(PHONE);

    assertError(
        verifyWithHeaders(code, token, Map.of("Origin", "https://evil.example")),
        ErrorCode.FORBIDDEN);
    assertError(
        verifyWithHeaders(code, token, Map.of("Referer", "https://evil.example/page")),
        ErrorCode.FORBIDDEN);
    assertError(verifyWithHeaders(code, token, Map.of("Origin", "null")), ErrorCode.FORBIDDEN);

    verifyWithHeaders(
            code,
            token,
            Map.of("Origin", "http://localhost:3000", "Referer", "http://localhost:3000/a"))
        .andExpect(status().isOk());
  }

  @Test
  void 헤더가_없는_서버_간_호출은_통과한다() throws Exception {
    RequestFixture f = requestFixture();
    String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());
    sendOtp("CLAIM", PHONE, token, null).andExpect(status().isOk());

    verifyWithHeaders(flow.lastSmsCode(PHONE), token, Map.of()).andExpect(status().isOk());
  }
}
