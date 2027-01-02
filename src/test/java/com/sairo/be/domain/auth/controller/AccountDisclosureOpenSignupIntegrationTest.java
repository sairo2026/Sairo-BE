package com.sairo.be.domain.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.sairo.be.domain.auth.service.AuthRateLimits;
import com.sairo.be.support.IntegrationTest;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class AccountDisclosureOpenSignupIntegrationTest extends AccountDisclosureTestBase {

  private static final String EMAIL_VERIFICATION = "/api/auth/signup/email/verification";
  private static final String PHONE_VERIFICATION = "/api/auth/phone-verification";

  @DynamicPropertySource
  static void settings(DynamicPropertyRegistry registry) {
    registry.add("sairo.launch.member-signup", () -> true);
    registry.add("sairo.auth.background-dispatch", () -> "async");
  }

  @Test
  void 가입을_연_동안에도_이메일_인증_요청은_메일_발송을_기다리지_않고_같은_응답을_준다() throws Exception {
    saveEmailUser(REGISTERED, null);

    assertSameWithoutWaitingForMail(
        EMAIL_VERIFICATION, emailBody(REGISTERED), emailBody(UNKNOWN), 202, 2);
  }

  @Test
  void 가입을_연_동안에도_인증번호_요청은_문자_발송을_기다리지_않고_같은_응답을_준다() throws Exception {
    saveEmailUser(REGISTERED, REGISTERED_PHONE);
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(blockedUntil(release)).when(sms).send(any());

    assertSameWhileSendingIsBlocked(
        release, PHONE_VERIFICATION, phoneBody(REGISTERED_PHONE), phoneBody(UNKNOWN_PHONE), 202);
    awaitQueuedTasks();
    verify(sms, times(2)).send(any());
  }

  @Test
  void 가입을_연_동안_보낼_자리가_없으면_같은_거절을_주고_자리가_나면_바로_다시_받는다() throws Exception {
    saveEmailUser(REGISTERED, REGISTERED_PHONE);

    assertRefusedAlikeUntilSlotsReturn(
        EMAIL_VERIFICATION, emailBody(REGISTERED), emailBody(UNKNOWN), 202);
    assertRefusedAlikeUntilSlotsReturn(
        PHONE_VERIFICATION, phoneBody(REGISTERED_PHONE), phoneBody(UNKNOWN_PHONE), 202);

    verify(mail, times(2)).send(any());
    verify(sms, times(2)).send(any());
  }

  @Test
  void 문자_발송이_실패해도_접수로_답하고_다시_받을_수_있다() throws Exception {
    doThrow(new IllegalStateException("발송 실패")).when(sms).send(any());
    assertThat(perform(PHONE_VERIFICATION, phoneBody(UNKNOWN_PHONE)).getStatus()).isEqualTo(202);
    awaitQueuedTasks();
    org.mockito.Mockito.reset(sms);
    rateLimiter.reset(AuthRateLimits.PHONE_SEND_INTERVAL, UNKNOWN_PHONE);

    assertThat(perform(PHONE_VERIFICATION, phoneBody(UNKNOWN_PHONE)).getStatus()).isEqualTo(202);
    awaitQueuedTasks();
    assertThat(
            perform(
                    "/api/auth/phone-verification/verify",
                    verifyBody(UNKNOWN_PHONE, flow.lastSmsCode(UNKNOWN_PHONE)))
                .getStatus())
        .isEqualTo(200);
  }
}
