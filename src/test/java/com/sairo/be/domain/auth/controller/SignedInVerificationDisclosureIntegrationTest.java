package com.sairo.be.domain.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import com.sairo.be.domain.auth.service.AuthRateLimits;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.AppUserBuilder;
import jakarta.servlet.http.Cookie;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class SignedInVerificationDisclosureIntegrationTest extends AccountDisclosureTestBase {

  private static final String LINK_EMAIL = "/api/me/login-methods/email/verification";
  private static final String CHANGE_EMAIL = "/api/me/contact/email/verification";
  private static final String CHANGE_PHONE = "/api/auth/phone-verification";
  private static final String ME = "me@example.com";

  @DynamicPropertySource
  static void settings(DynamicPropertyRegistry registry) {
    registry.add("sairo.auth.background-dispatch", () -> "async");
  }

  @Test
  void 이메일_연결은_남이_쓰는_주소와_안_쓰는_주소에_같은_응답을_발송이_끝난_뒤_준다() throws Exception {
    saveEmailUser(REGISTERED, null);

    assertSameAfterMail(LINK_EMAIL, kakaoSession());
  }

  @Test
  void 이메일_변경은_남이_쓰는_주소와_안_쓰는_주소에_같은_응답을_발송이_끝난_뒤_준다() throws Exception {
    saveEmailUser(REGISTERED, null);

    assertSameAfterMail(CHANGE_EMAIL, emailSession());
  }

  @Test
  void 휴대폰_변경은_남이_쓰는_번호와_안_쓰는_번호에_같은_응답을_발송이_끝난_뒤_준다() throws Exception {
    saveEmailUser(REGISTERED, REGISTERED_PHONE);
    Cookie session = emailSession();
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(blockedUntil(release)).when(sms).send(any());

    assertSameAfterSending(
        CHANGE_PHONE,
        changeBody(REGISTERED_PHONE),
        changeBody(UNKNOWN_PHONE),
        session,
        release,
        () -> verify(sms, timeout(10_000).times(2)).send(any()));
  }

  @Test
  void 발송이_실패해도_남이_쓰는_것과_안_쓰는_것에_같은_오류를_바로_준다() throws Exception {
    saveEmailUser(REGISTERED, REGISTERED_PHONE);
    Cookie kakao = kakaoSession();
    Cookie email = emailSession();
    doThrow(new MailDeliveryException(false, true, "SES_503")).when(mail).send(any());
    doThrow(new IllegalStateException("발송 실패")).when(sms).send(any());

    assertSameFailure(LINK_EMAIL, emailBody(REGISTERED), emailBody(UNKNOWN), kakao);
    allowEmailsAgain();
    assertSameFailure(CHANGE_EMAIL, emailBody(REGISTERED), emailBody(UNKNOWN), email);
    assertSameFailure(CHANGE_PHONE, changeBody(REGISTERED_PHONE), changeBody(UNKNOWN_PHONE), email);
  }

  private void allowEmailsAgain() {
    for (String address : new String[] {REGISTERED, UNKNOWN}) {
      rateLimiter.reset(AuthRateLimits.EMAIL_SEND_INTERVAL, address);
    }
  }

  private void assertSameFailure(String url, String usedBody, String unusedBody, Cookie session)
      throws Exception {
    MockHttpServletResponse used = perform(url, usedBody, session);
    MockHttpServletResponse unused = perform(url, unusedBody, session);
    assertThat(used.getStatus()).isGreaterThanOrEqualTo(500);
    assertThat(unused.getStatus()).isEqualTo(used.getStatus());
    assertThat(comparable(unused)).isEqualTo(comparable(used));
  }

  private void assertSameAfterMail(String url, Cookie session) throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(blockedUntil(release)).when(mail).send(any());

    assertSameAfterSending(
        url,
        emailBody(REGISTERED),
        emailBody(UNKNOWN),
        session,
        release,
        () -> verify(mail, timeout(10_000).times(2)).send(any()));
  }

  private void assertSameAfterSending(
      String url,
      String usedBody,
      String unusedBody,
      Cookie session,
      CountDownLatch release,
      Runnable bothSending)
      throws Exception {
    ExecutorService requests = Executors.newFixedThreadPool(2);
    try {
      Future<MockHttpServletResponse> used = requests.submit(() -> perform(url, usedBody, session));
      Future<MockHttpServletResponse> unused =
          requests.submit(() -> perform(url, unusedBody, session));
      bothSending.run();
      TimeUnit.MILLISECONDS.sleep(500);
      assertThat(used.isDone()).isFalse();
      assertThat(unused.isDone()).isFalse();
      release.countDown();

      MockHttpServletResponse usedAnswer = used.get(10, TimeUnit.SECONDS);
      MockHttpServletResponse unusedAnswer = unused.get(10, TimeUnit.SECONDS);
      assertThat(usedAnswer.getStatus()).isEqualTo(202);
      assertThat(unusedAnswer.getStatus()).isEqualTo(202);
      assertThat(comparable(unusedAnswer)).isEqualTo(comparable(usedAnswer));
      bothSending.run();
    } finally {
      release.countDown();
      requests.shutdown();
      assertThat(requests.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private Cookie kakaoSession() {
    return kakaoSessionFor(
        appUserRepository.saveAndFlush(
            AppUserBuilder.anAppUser().kakaoProviderKey("8001199").build()));
  }

  private Cookie emailSession() throws Exception {
    saveEmailUser(ME, null);
    Cookie session = login(ME, PASSWORD);
    grantStepUp(session);
    return session;
  }

  private static String changeBody(String phone) {
    return "{\"phone\":\"" + phone + "\",\"purpose\":\"CHANGE\"}";
  }
}
