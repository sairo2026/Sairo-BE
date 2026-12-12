package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.service.AuthRateLimits;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
class EmailDeliveryUnavailableIntegrationTest extends AuthIntegrationTestBase {

  @MockitoSpyBean private StubMailSender stubMail;

  @Autowired private RequestRateLimiter rateLimiter;

  private static final List<MailDeliveryException> FAILURES =
      List.of(
          new MailDeliveryException(true, true, "MessageRejectedException"),
          new MailDeliveryException(false, true, "SES_503"),
          new MailDeliveryException(false, false, true, "UnknownHostException"),
          new MailDeliveryException(false, false, false, "SdkClientException"));

  @Test
  void 회원가입_인증_메일은_영구_일시_요청전_불명확_실패_모두_503으로_같은_문구를_돌려준다() throws Exception {
    for (MailDeliveryException failure : FAILURES) {
      doThrow(failure).when(stubMail).send(any());
      assertError(
          mockMvc.perform(
              jsonPost(
                  "/api/auth/signup/email/verification",
                  "{\"email\":\"new" + failure.code().length() + "@example.test\"}")),
          ErrorCode.EMAIL_DELIVERY_UNAVAILABLE);
      org.mockito.Mockito.reset(stubMail);
    }
    assertThat(ErrorCode.EMAIL_DELIVERY_UNAVAILABLE.getMessage())
        .isEqualTo("이메일을 보내지 못했습니다. 잠시 후 다시 시도해 주세요.");
  }

  @Test
  void 비밀번호_재설정은_메일이_실패해도_가입_여부와_무관하게_같은_성공_응답이다() throws Exception {
    saveEmailUser("agent@example.test", null);
    for (MailDeliveryException failure : FAILURES) {
      doThrow(failure).when(stubMail).send(any());
      mockMvc
          .perform(
              jsonPost("/api/auth/password/reset-request", "{\"email\":\"agent@example.test\"}"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.accepted").value(true));
      mockMvc
          .perform(
              jsonPost("/api/auth/password/reset-request", "{\"email\":\"none@example.test\"}"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.accepted").value(true));
      org.mockito.Mockito.reset(stubMail);
      rateLimiter.reset(AuthRateLimits.PASSWORD_RESET_INTERVAL, "agent@example.test");
      rateLimiter.reset(AuthRateLimits.PASSWORD_RESET_INTERVAL, "none@example.test");
    }
  }
}
