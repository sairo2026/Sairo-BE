package com.sairo.be.domain.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.sairo.be.domain.auth.service.AuthRateLimits;
import com.sairo.be.support.IntegrationTest;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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

  @Test
  void 대기열에서_기다리는_사이_바뀌거나_만료된_인증_링크는_보내지_않는다() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(blockedUntil(release)).when(mail).send(any());
    ExecutorService requests = Executors.newSingleThreadExecutor();
    try {
      requests
          .submit(
              () -> {
                for (String email : List.of("first@example.com", "second@example.com")) {
                  perform(EMAIL_VERIFICATION, emailBody(email));
                }
                verify(mail, timeout(10_000).times(2)).send(any());
                perform(EMAIL_VERIFICATION, emailBody("late@example.com"));
                jdbcTemplate.update(
                    "UPDATE email_verification_token SET issued_at = now() - interval '31"
                        + " minutes', expires_at = now() - interval '1 minute' WHERE email ="
                        + " 'late@example.com'");
                assertThat(perform(EMAIL_VERIFICATION, emailBody(UNKNOWN)).getStatus())
                    .isEqualTo(202);
                rateLimiter.reset(AuthRateLimits.EMAIL_SEND_INTERVAL, UNKNOWN);
                assertThat(perform(EMAIL_VERIFICATION, emailBody(UNKNOWN)).getStatus())
                    .isEqualTo(202);
                return null;
              })
          .get(20, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      requests.shutdown();
      assertThat(requests.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
    awaitQueuedTasks();

    assertThat(
            jdbcTemplate.queryForList(
                "SELECT superseded_at IS NOT NULL FROM email_verification_token WHERE email = ?"
                    + " ORDER BY id",
                Boolean.class,
                UNKNOWN))
        .containsExactly(true, false);
    assertThat(mailSender.sent()).extracting(m -> m.to()).doesNotContain("late@example.com");
    assertThat(mailSender.sent()).filteredOn(m -> m.to().equals(UNKNOWN)).hasSize(1);
    assertThat(
            perform(
                    "/api/auth/signup/email/verify",
                    "{\"token\":\"" + flow.lastMailToken(UNKNOWN) + "\"}")
                .getStatus())
        .isEqualTo(200);
  }
}
