package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.global.port.stub.StubSmsSender;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
class AccountDisclosureIntegrationTest extends AuthIntegrationTestBase {

  private static final String REGISTERED = "agent@example.com";
  private static final String UNKNOWN = "agent@example.org";
  private static final String REGISTERED_PHONE = "010-1234-5678";
  private static final String UNKNOWN_PHONE = "010-8765-4321";
  private static final Duration LOGIN_FLOOR = Duration.ofMillis(1500);

  @MockitoSpyBean private StubMailSender mail;
  @MockitoSpyBean private StubSmsSender sms;

  @DynamicPropertySource
  static void settings(DynamicPropertyRegistry registry) {
    registry.add("sairo.launch.member-signup", () -> false);
    registry.add("sairo.auth.background-dispatch", () -> "async");
    registry.add("sairo.auth.login-failure-floor", () -> LOGIN_FLOOR.toMillis() + "ms");
  }

  @Test
  void 비밀번호_재설정_요청은_메일_발송을_기다리지_않고_같은_응답을_준다() throws Exception {
    saveEmailUser(REGISTERED, null);

    assertSameWithoutWaitingForMail(
        "/api/auth/password/reset-request", emailBody(REGISTERED), emailBody(UNKNOWN), 200);
  }

  @Test
  void 가입을_닫은_동안_이메일_인증_요청은_메일_발송을_기다리지_않고_같은_응답을_준다() throws Exception {
    saveEmailUser(REGISTERED, null);

    assertSameWithoutWaitingForMail(
        "/api/auth/signup/email/verification", emailBody(REGISTERED), emailBody(UNKNOWN), 202);
  }

  @Test
  void 가입을_닫은_동안_인증번호_요청은_문자_발송을_기다리지_않고_같은_응답을_준다() throws Exception {
    saveEmailUser(REGISTERED, REGISTERED_PHONE);
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(blockedUntil(release)).when(sms).send(any());

    assertSameWhileSendingIsBlocked(
        release,
        "/api/auth/phone-verification",
        phoneBody(REGISTERED_PHONE),
        phoneBody(UNKNOWN_PHONE),
        202);
    verify(sms, timeout(10_000).times(1)).send(any());
  }

  @Test
  void 가입을_닫은_동안_틀린_인증번호는_가입한_번호와_가입하지_않은_번호에_같은_오류를_준다() throws Exception {
    saveEmailUser(REGISTERED, REGISTERED_PHONE);
    perform("/api/auth/phone-verification", phoneBody(REGISTERED_PHONE));
    perform("/api/auth/phone-verification", phoneBody(UNKNOWN_PHONE));
    for (int i = 0; i < 100 && smsSender.sent().isEmpty(); i++) {
      TimeUnit.MILLISECONDS.sleep(100);
    }
    assertThat(smsSender.sent()).hasSize(1);
    String sent = flow.lastSmsCode(REGISTERED_PHONE);
    String wrong = sent.equals("000000") ? "000001" : "000000";

    MockHttpServletResponse registered =
        perform("/api/auth/phone-verification/verify", verifyBody(REGISTERED_PHONE, wrong));
    MockHttpServletResponse unknown =
        perform("/api/auth/phone-verification/verify", verifyBody(UNKNOWN_PHONE, wrong));

    assertThat(unknown.getStatus()).isEqualTo(registered.getStatus());
    assertThat(comparable(unknown)).isEqualTo(comparable(registered));
  }

  @Test
  void 로그인_실패는_계정_유무와_관계없이_같은_응답이고_정한_시간보다_빨리_끝나지_않는다() throws Exception {
    saveEmailUser(REGISTERED, null);

    long registeredStart = System.nanoTime();
    MockHttpServletResponse registered = perform("/api/auth/login", loginBody(REGISTERED));
    Duration registeredTime = Duration.ofNanos(System.nanoTime() - registeredStart);
    long unknownStart = System.nanoTime();
    MockHttpServletResponse unknown = perform("/api/auth/login", loginBody(UNKNOWN));
    Duration unknownTime = Duration.ofNanos(System.nanoTime() - unknownStart);

    assertThat(registered.getStatus()).isEqualTo(401);
    assertThat(unknown.getStatus()).isEqualTo(401);
    assertThat(comparable(unknown)).isEqualTo(comparable(registered));
    assertThat(registeredTime).isGreaterThanOrEqualTo(LOGIN_FLOOR);
    assertThat(unknownTime).isGreaterThanOrEqualTo(LOGIN_FLOOR);
  }

  private void assertSameWithoutWaitingForMail(
      String url, String registeredBody, String unknownBody, int expectedStatus) throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(blockedUntil(release)).when(mail).send(any());

    assertSameWhileSendingIsBlocked(release, url, registeredBody, unknownBody, expectedStatus);
    verify(mail, timeout(10_000).times(1)).send(any());
  }

  private void assertSameWhileSendingIsBlocked(
      CountDownLatch release,
      String url,
      String registeredBody,
      String unknownBody,
      int expectedStatus)
      throws Exception {
    ExecutorService requests = Executors.newSingleThreadExecutor();
    try {
      MockHttpServletResponse registered =
          requests.submit(() -> perform(url, registeredBody)).get(10, TimeUnit.SECONDS);
      MockHttpServletResponse unknown =
          requests.submit(() -> perform(url, unknownBody)).get(10, TimeUnit.SECONDS);
      assertThat(registered.getStatus()).isEqualTo(expectedStatus);
      assertThat(unknown.getStatus()).isEqualTo(expectedStatus);
      assertThat(comparable(unknown)).isEqualTo(comparable(registered));
    } finally {
      release.countDown();
      requests.shutdown();
      assertThat(requests.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private static Answer<Object> blockedUntil(CountDownLatch release) {
    return invocation -> {
      assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
      return invocation.callRealMethod();
    };
  }

  private MockHttpServletResponse perform(String url, String body) throws Exception {
    return mockMvc.perform(jsonPost(url, body)).andReturn().getResponse();
  }

  private static String comparable(MockHttpServletResponse response) throws Exception {
    return response
        .getContentAsString()
        .replaceFirst("\"traceId\":\"[^\"]*\"", "\"traceId\":\"\"")
        .replace("example.org", "example.com");
  }

  private static String emailBody(String email) {
    return "{\"email\":\"" + email + "\"}";
  }

  private static String loginBody(String email) {
    return "{\"email\":\"" + email + "\",\"password\":\"Wrong-pass#12\"}";
  }

  private static String phoneBody(String phone) {
    return "{\"phone\":\"" + phone + "\",\"purpose\":\"SIGNUP\"}";
  }

  private static String verifyBody(String phone, String code) {
    return "{\"phone\":\"" + phone + "\",\"purpose\":\"SIGNUP\",\"code\":\"" + code + "\"}";
  }
}
