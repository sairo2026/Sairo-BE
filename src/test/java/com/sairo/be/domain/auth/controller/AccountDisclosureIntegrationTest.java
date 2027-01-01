package com.sairo.be.domain.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.repository.EmailVerificationTokenRepository;
import com.sairo.be.domain.auth.repository.PasswordResetTokenRepository;
import com.sairo.be.domain.auth.service.AuthRateLimits;
import com.sairo.be.domain.auth.service.EmailVerificationTokenIssuer;
import com.sairo.be.domain.auth.service.PasswordResetTokenIssuer;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class AccountDisclosureIntegrationTest extends AccountDisclosureTestBase {

  private static final String PHONE_VERIFICATION = "/api/auth/phone-verification";
  private static final Duration LOGIN_FLOOR = Duration.ofMillis(1500);
  private static final String RESET_REQUEST = "/api/auth/password/reset-request";

  @Autowired private DataSource dataSource;
  @Autowired private PasswordResetTokenIssuer resetIssuer;
  @Autowired private PasswordResetTokenRepository resetTokens;
  @Autowired private EmailVerificationTokenIssuer emailIssuer;
  @Autowired private EmailVerificationTokenRepository emailTokens;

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
        "/api/auth/password/reset-request", emailBody(REGISTERED), emailBody(UNKNOWN), 200, 1);
  }

  @Test
  void 가입을_닫은_동안_이메일_인증_요청은_메일_발송을_기다리지_않고_같은_응답을_준다() throws Exception {
    saveEmailUser(REGISTERED, null);

    assertSameWithoutWaitingForMail(
        "/api/auth/signup/email/verification", emailBody(REGISTERED), emailBody(UNKNOWN), 202, 1);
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
    awaitQueuedTasks();
    verify(sms, times(1)).send(any());
  }

  @Test
  void 보낼_자리가_없으면_가입_여부와_관계없이_같은_거절을_주고_자리가_나면_바로_다시_받는다() throws Exception {
    saveEmailUser(REGISTERED, REGISTERED_PHONE);

    assertRefusedAlikeUntilSlotsReturn(
        RESET_REQUEST, emailBody(REGISTERED), emailBody(UNKNOWN), 200);
    assertRefusedAlikeUntilSlotsReturn(
        "/api/auth/signup/email/verification", emailBody(REGISTERED), emailBody(UNKNOWN), 202);
    assertRefusedAlikeUntilSlotsReturn(
        "/api/auth/phone-verification", phoneBody(REGISTERED_PHONE), phoneBody(UNKNOWN_PHONE), 202);

    verify(mail, times(2)).send(any());
    verify(sms, times(1)).send(any());
  }

  @Test
  void 늦게_실행된_앞_요청은_다른_서버가_먼저_보낸_재설정_링크를_무효로_만들지_않는다() throws Exception {
    CountDownLatch release = occupySenders();
    assertThat(perform(RESET_REQUEST, emailBody(REGISTERED)).getStatus()).isEqualTo(200);
    String newer = resetIssuer.issueToken(REGISTERED, resetTokens.latestId()).orElseThrow().token();
    release.countDown();
    awaitQueuedTasks();

    verify(mail, never()).send(any());
    assertThat(resetTokens.findByTokenHash(HmacSupport.sha256Hex(newer)))
        .get()
        .matches(token -> token.isUsable());
    assertThat(
            perform(
                    "/api/auth/password/reset",
                    "{\"token\":\"" + newer + "\",\"newPassword\":\"Newpass#1234\"}")
                .getStatus())
        .isEqualTo(204);
  }

  @Test
  void 늦게_실행된_앞_요청은_다른_서버가_먼저_보낸_계정_복구_링크를_무효로_만들지_않는다() throws Exception {
    CountDownLatch release = occupySenders();
    String url = "/api/auth/signup/email/verification";
    assertThat(perform(url, emailBody(REGISTERED)).getStatus()).isEqualTo(202);
    String newer =
        emailIssuer.issueRecovery(REGISTERED, emailTokens.latestId()).orElseThrow().token();
    release.countDown();
    awaitQueuedTasks();

    verify(mail, never()).send(any());
    assertThat(emailTokens.findByTokenHash(HmacSupport.sha256Hex(newer)))
        .get()
        .matches(token -> token.isUsable());
  }

  @Test
  void 앞서_끝난_토큰이_있어도_새_요청은_새_링크를_보낸다() throws Exception {
    saveEmailUser(REGISTERED, null);
    for (int i = 0; i < 2; i++) {
      assertThat(perform(RESET_REQUEST, emailBody(REGISTERED)).getStatus()).isEqualTo(200);
      awaitQueuedTasks();
      rateLimiter.reset(AuthRateLimits.PASSWORD_RESET_INTERVAL, REGISTERED);
    }

    verify(mail, times(2)).send(any());
  }

  @Test
  void 가입을_닫은_동안_틀린_인증번호는_가입한_번호와_가입하지_않은_번호에_같은_오류를_준다() throws Exception {
    saveEmailUser(REGISTERED, REGISTERED_PHONE);
    perform("/api/auth/phone-verification", phoneBody(REGISTERED_PHONE));
    perform("/api/auth/phone-verification", phoneBody(UNKNOWN_PHONE));
    awaitQueuedTasks();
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

  @Test
  void 기다렸다_보내는_로그인_실패는_바로_보내는_오류와_머리글이_같고_한_번씩만_세며_기존_세션을_건드리지_않는다() throws Exception {
    saveEmailUser(REGISTERED, null);
    Cookie session = login(REGISTERED, PASSWORD);
    Set<String> delayedHeaders = null;
    for (int attempt = 1; attempt <= 5; attempt++) {
      MockHttpServletResponse failed = perform("/api/auth/login", loginBody(REGISTERED), session);
      assertThat(failed.getStatus()).isEqualTo(401);
      assertThat(failed.getContentAsString())
          .contains("\"code\":\"INVALID_CREDENTIALS\"", "\"failedAttempts\":" + attempt)
          .contains("\"traceId\":\"" + failed.getHeader("X-Trace-Id") + "\"");
      assertThat(AuthFlowSupport.sessionCookie(failed)).isNull();
      delayedHeaders = new HashSet<>(failed.getHeaderNames());
    }
    MockHttpServletResponse locked = perform("/api/auth/login", loginBody(REGISTERED), session);
    assertThat(locked.getContentAsString()).contains("\"code\":\"LOGIN_LOCKED\"");
    Set<String> immediateHeaders = new HashSet<>(locked.getHeaderNames());
    immediateHeaders.remove("Retry-After");
    assertThat(delayedHeaders).isEqualTo(immediateHeaders);
    mockMvc.perform(get("/api/me").cookie(session)).andExpect(status().isOk());
  }

  @Test
  void 대기열에서_기다리는_사이_다시_받으면_나중_인증번호만_보낸다() throws Exception {
    CountDownLatch release = occupySenders();
    MockHttpServletResponse first =
        perform("/api/auth/phone-verification", phoneBody(REGISTERED_PHONE));
    Set<Object> firstCodes = issuedCodes();
    rateLimiter.reset(AuthRateLimits.PHONE_SEND_INTERVAL, REGISTERED_PHONE);
    MockHttpServletResponse second =
        perform("/api/auth/phone-verification", phoneBody(REGISTERED_PHONE));
    Set<Object> secondCodes = issuedCodes();
    release.countDown();
    awaitQueuedTasks();

    assertThat(first.getStatus()).isEqualTo(202);
    assertThat(second.getStatus()).isEqualTo(202);
    assertThat(secondCodes).hasSameSizeAs(firstCodes);
    assertThat(firstCodes.stream().filter(code -> !secondCodes.contains(code))).hasSize(1);
    assertThat(smsSender.sent()).filteredOn(m -> m.toPhone().equals(REGISTERED_PHONE)).hasSize(1);
    MockHttpServletResponse verified =
        perform(
            "/api/auth/phone-verification/verify",
            verifyBody(REGISTERED_PHONE, flow.lastSmsCode(REGISTERED_PHONE)));
    assertThat(verified.getStatus()).isEqualTo(200);
  }

  @Test
  void 회원_조회를_기다리는_사이_다시_받으면_앞_인증번호는_보내지_않는다() throws Exception {
    saveEmailUser(REGISTERED, REGISTERED_PHONE);
    try (Connection blocker = dataSource.getConnection();
        Statement statement = blocker.createStatement()) {
      blocker.setAutoCommit(false);
      statement.execute("LOCK TABLE app_user IN ACCESS EXCLUSIVE MODE");
      assertThat(perform(PHONE_VERIFICATION, phoneBody(REGISTERED_PHONE)).getStatus())
          .isEqualTo(202);
      await().atMost(Duration.ofSeconds(10)).until(() -> waitingForUsers() == 1);
      rateLimiter.reset(AuthRateLimits.PHONE_SEND_INTERVAL, REGISTERED_PHONE);
      assertThat(perform(PHONE_VERIFICATION, phoneBody(REGISTERED_PHONE)).getStatus())
          .isEqualTo(202);
      blocker.rollback();
      blocker.setAutoCommit(true);
    }
    awaitQueuedTasks();

    assertThat(smsSender.sent()).hasSize(1);
    assertThat(
            perform(
                    PHONE_VERIFICATION + "/verify",
                    verifyBody(REGISTERED_PHONE, flow.lastSmsCode(REGISTERED_PHONE)))
                .getStatus())
        .isEqualTo(200);
  }

  private int waitingForUsers() {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM pg_locks WHERE NOT granted AND relation = 'app_user'::regclass",
        Integer.class);
  }

  @Test
  void 대기열에서_5분_넘게_기다린_인증번호도_보내고_유효시간은_보낼_때부터_센다() throws Exception {
    CountDownLatch release = occupySenders();
    for (String phone : List.of(REGISTERED_PHONE, UNKNOWN_PHONE)) {
      assertThat(perform("/api/auth/phone-verification", phoneBody(phone)).getStatus())
          .isEqualTo(202);
    }
    Set<String> keys = redisTemplate.keys("sairo:phone-code:SIGNUP:*");
    String past = String.valueOf(Instant.now().minusSeconds(301).getEpochSecond());
    for (String key : keys) {
      redisTemplate.opsForHash().put(key, "issuedAt", past);
    }
    assertThat(keys.stream().filter(key -> redisTemplate.getExpire(key) > 900)).hasSize(2);
    long released = Instant.now().getEpochSecond();
    release.countDown();
    awaitQueuedTasks();

    List<Long> restarted =
        keys.stream()
            .map(key -> Long.valueOf((String) redisTemplate.opsForHash().get(key, "issuedAt")))
            .filter(issuedAt -> issuedAt >= released)
            .toList();
    assertThat(restarted).hasSize(2);
    assertThat(keys).allMatch(key -> redisTemplate.getExpire(key) <= 900);
    assertThat(smsSender.sent()).filteredOn(m -> m.toPhone().equals(UNKNOWN_PHONE)).isEmpty();
    assertThat(
            perform(
                    "/api/auth/phone-verification/verify",
                    verifyBody(REGISTERED_PHONE, flow.lastSmsCode(REGISTERED_PHONE)))
                .getStatus())
        .isEqualTo(200);
  }

  private Set<Object> issuedCodes() {
    Set<Object> codes = new HashSet<>();
    redisTemplate
        .keys("sairo:phone-code:SIGNUP:*")
        .forEach(key -> codes.add(redisTemplate.opsForHash().get(key, "codeHash")));
    return codes;
  }

  private CountDownLatch occupySenders() throws Exception {
    saveEmailUser(REGISTERED, REGISTERED_PHONE);
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(blockedUntil(release)).when(sms).send(any());
    for (int i = 1; i <= SENDERS; i++) {
      String phone = "010-1111-000" + i;
      saveEmailUser(phone + "@example.com", phone);
      perform("/api/auth/phone-verification", phoneBody(phone));
    }
    verify(sms, timeout(10_000).times(SENDERS)).send(any());
    return release;
  }
}
