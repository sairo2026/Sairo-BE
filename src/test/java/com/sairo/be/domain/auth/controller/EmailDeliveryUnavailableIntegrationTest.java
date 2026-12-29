package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.service.AuthRateLimits;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.AppUserBuilder;
import jakarta.servlet.http.Cookie;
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
  void 회원가입_인증_메일은_발송_실패와_가입_여부에_관계없이_같은_접수_응답을_준다() throws Exception {
    for (MailDeliveryException failure : FAILURES) {
      String existing = "existing" + failure.code().length() + "@example.test";
      String unknown = "new" + failure.code().length() + "@example.test";
      saveEmailUser(existing, null);
      doThrow(failure).when(stubMail).send(any());
      String existingResponse =
          mockMvc
              .perform(
                  jsonPost(
                      "/api/auth/signup/email/verification", "{\"email\":\"" + existing + "\"}"))
              .andExpect(status().isAccepted())
              .andExpect(jsonPath("$.accepted").value(true))
              .andReturn()
              .getResponse()
              .getContentAsString();
      String unknownResponse =
          mockMvc
              .perform(
                  jsonPost(
                      "/api/auth/signup/email/verification", "{\"email\":\"" + unknown + "\"}"))
              .andExpect(status().isAccepted())
              .andExpect(jsonPath("$.accepted").value(true))
              .andReturn()
              .getResponse()
              .getContentAsString();
      assertThat(existingResponse).contains("\"statusTicket\":\"").doesNotContain(failure.code());
      assertThat(withoutTicketValue(existingResponse))
          .isEqualTo(withoutTicketValue(unknownResponse));
      verify(stubMail, times(2)).send(any());
      org.mockito.Mockito.reset(stubMail);
    }
  }

  private static String withoutTicketValue(String response) {
    return response
        .replaceFirst("\"statusTicket\":\"[^\"]+\"", "\"statusTicket\":\"\"")
        .replaceFirst("\"maskedEmail\":\"[^\"]+\"", "\"maskedEmail\":\"\"");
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

  @Test
  void 로그인한_회원의_이메일_연결과_변경은_발송_실패를_바로_알린다() throws Exception {
    Cookie kakao =
        kakaoSessionFor(
            appUserRepository.saveAndFlush(
                AppUserBuilder.anAppUser().kakaoProviderKey("8001099").build()));
    saveEmailUser("agent@example.test", null);
    Cookie email = login("agent@example.test", PASSWORD);
    grantStepUp(email);
    doThrow(FAILURES.get(1)).when(stubMail).send(any());

    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/me/login-methods/email/verification",
                "{\"email\":\"link@example.test\"}",
                kakao)),
        ErrorCode.EMAIL_DELIVERY_UNAVAILABLE);
    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/me/contact/email/verification",
                "{\"email\":\"change@example.test\"}",
                email)),
        ErrorCode.EMAIL_DELIVERY_UNAVAILABLE);
  }
}
