package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.AuthFlowSupport.withCsrf;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;

@IntegrationTest
@TestPropertySource(properties = "app.ops.trusted-device.enabled=true")
class OperatorTrustedDeviceIntegrationTest extends OpsIntegrationTestBase {

  private static final String DEVICES = "/api/ops/auth/trusted-devices";
  private static final String REFRESH = "/api/ops/auth/refresh";
  private static final String AGENT = "Browser integration fixture";

  @Test
  void rotatesAfterBrowserRestartAndRevokesTheFamilyOnReplay() throws Exception {
    Operator operator = createOperator("trusted-1", "운영자", OperatorRole.OPS);
    Cookie access = operatorSession(operator);
    assertError(
        mockMvc.perform(jsonPost(DEVICES, "{\"label\":\"Desk\"}", access)),
        ErrorCode.STEP_UP_REQUIRED);
    Cookie initial = enroll(operator, access);
    mockMvc
        .perform(post(REFRESH).cookie(initial).header("User-Agent", AGENT))
        .andExpect(status().isForbidden());

    MvcResult restored = refresh(initial, AGENT, 204);
    Cookie shortSession = opsCookieOf(restored);
    Cookie next = refreshCookie(restored);
    assertThat(next.getValue()).isNotEqualTo(initial.getValue());
    mockMvc
        .perform(get("/api/ops/me").cookie(shortSession).header("User-Agent", AGENT))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.operatorId").value(operator.id()));
    assertError(
        mockMvc.perform(
            jsonPost(DEVICES, "{\"label\":\"Other\"}", shortSession).header("User-Agent", AGENT)),
        ErrorCode.STEP_UP_REQUIRED);

    refresh(initial, AGENT, 401);
    refresh(next, AGENT, 401);
    mockMvc
        .perform(get("/api/ops/me").cookie(shortSession).header("User-Agent", AGENT))
        .andExpect(status().isUnauthorized());
    assertThat(
            jdbcTemplate.queryForObject(
                """
        SELECT COUNT(*) FROM ops_audit_log WHERE operator_account_id = ?
          AND action_type = 'OPERATOR_TRUSTED_DEVICE_REPLAY'
        """,
                Integer.class,
                operator.id()))
        .isEqualTo(1);
  }

  @Test
  void expiryAndRiskDoNotRestoreADevice() throws Exception {
    Operator idle = createOperator("trusted-2", "운영자", OperatorRole.OPS);
    Cookie idleToken = enroll(idle, operatorSession(idle));
    jdbcTemplate.update(
        """
        UPDATE operator_trusted_device SET created_at = now() - interval '40 days',
          last_active_at = now() - interval '30 days' WHERE operator_account_id = ?
        """,
        idle.id());
    refresh(idleToken, AGENT, 401);

    Operator expired = createOperator("trusted-3", "운영자", OperatorRole.OPS);
    Cookie expiredToken = enroll(expired, operatorSession(expired));
    jdbcTemplate.update(
        """
        UPDATE operator_trusted_device SET created_at = now() - interval '90 days',
          last_active_at = now() - interval '1 day', expires_at = now() - interval '1 second'
          WHERE operator_account_id = ?
        """,
        expired.id());
    refresh(expiredToken, AGENT, 401);

    Operator risky = createOperator("trusted-4", "운영자", OperatorRole.OPS);
    Cookie riskyToken = enroll(risky, operatorSession(risky));
    refresh(riskyToken, "New browser", 401);
    refresh(riskyToken, AGENT, 401);
  }

  @Test
  void anotherOperatorCannotRevokeDeviceAndLogoutRevokesIt() throws Exception {
    Operator owner = createOperator("trusted-5", "운영자", OperatorRole.OPS);
    Cookie access = operatorSession(owner);
    Cookie token = enroll(owner, access);
    UUID id =
        jdbcTemplate.queryForObject(
            "SELECT id FROM operator_trusted_device WHERE operator_account_id = ?",
            UUID.class,
            owner.id());
    Operator other = createOperator("trusted-6", "다른 운영자", OperatorRole.OPS);
    mockMvc
        .perform(withCsrf(delete(DEVICES + "/{id}", id).cookie(operatorSession(other))))
        .andExpect(status().isNoContent());
    mockMvc
        .perform(get(DEVICES).cookie(access).header("User-Agent", AGENT))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].current").value(true));
    mockMvc
        .perform(
            withCsrf(
                post("/api/ops/auth/logout").cookie(access, token).header("User-Agent", AGENT)))
        .andExpect(status().isNoContent());
    refresh(token, AGENT, 401);
  }

  @Test
  void simultaneousRefreshHasOneWinnerAndRevokesTheWholeFamilyWhenReuseIsDetected()
      throws Exception {
    Operator owner = createOperator("trusted-7", "운영자", OperatorRole.OPS);
    Cookie token = enroll(owner, operatorSession(owner));
    CountDownLatch start = new CountDownLatch(1);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var request =
          (java.util.concurrent.Callable<MvcResult>)
              () -> {
                start.await();
                return mockMvc
                    .perform(
                        withCsrf(
                            post(REFRESH)
                                .cookie(new Cookie(token.getName(), token.getValue()))
                                .header("User-Agent", AGENT)))
                    .andReturn();
              };
      var first = workers.submit(request);
      var second = workers.submit(request);
      start.countDown();
      MvcResult a = first.get(10, TimeUnit.SECONDS);
      MvcResult b = second.get(10, TimeUnit.SECONDS);
      assertThat(new int[] {a.getResponse().getStatus(), b.getResponse().getStatus()})
          .containsExactlyInAnyOrder(204, 401);
      refresh(refreshCookie(a.getResponse().getStatus() == 204 ? a : b), AGENT, 401);
    }
  }

  @Test
  void roleChangeAndDisableImmediatelyRevokeTheDevice() throws Exception {
    Operator admin = createOperator("trusted-8", "관리자", OperatorRole.SECURITY_ADMIN);
    Cookie adminSession = operatorSession(admin);
    mockMvc
        .perform(
            jsonPost("/api/ops/auth/step-up", "{\"otpCode\":\"" + otp(admin) + "\"}", adminSession))
        .andExpect(status().isOk());
    Operator target = createOperator("trusted-9", "운영자", OperatorRole.OPS);
    Cookie targetSession = operatorSession(target);
    Cookie token = enroll(target, targetSession);
    mockMvc
        .perform(
            jsonPost(
                "/api/ops/operators/" + target.id() + "/roles",
                "{\"roles\":[\"REVIEW\"]}",
                adminSession))
        .andExpect(status().isOk());
    refresh(token, AGENT, 401);
    mockMvc
        .perform(get("/api/ops/me").cookie(targetSession).header("User-Agent", AGENT))
        .andExpect(status().isUnauthorized());

    Operator disabled = createOperator("trusted-10", "비활성 대상", OperatorRole.OPS);
    Cookie disabledToken = enroll(disabled, operatorSession(disabled));
    mockMvc
        .perform(
            jsonPost(
                "/api/ops/operators/" + disabled.id() + "/disable",
                "{\"reason\":\"test\"}",
                adminSession))
        .andExpect(status().isOk());
    refresh(disabledToken, AGENT, 401);
  }

  @Test
  void completingMfaForAnotherOperatorRetiresThePreviousBrowserCredential() throws Exception {
    Operator first = createOperator("trusted-11", "첫 운영자", OperatorRole.OPS);
    Cookie token = enroll(first, operatorSession(first));
    Operator second = createOperator("71123012", "다른 운영자", OperatorRole.OPS);
    OpsStart oauth = startOps("/api/ops/auth/kakao/start");
    MvcResult callback =
        mockMvc
            .perform(
                get("/api/ops/auth/kakao/callback")
                    .cookie(oauth.cookie())
                    .param("code", second.kakaoKey())
                    .param("state", oauth.state()))
            .andExpect(status().isFound())
            .andReturn();
    Cookie pending = opsCookieOf(callback);
    assertThat(pending).isNotNull();
    MvcResult verified =
        mockMvc
            .perform(
                jsonPost(
                    "/api/ops/auth/mfa/verify",
                    "{\"otpCode\":\"" + otp(second) + "\"}",
                    pending,
                    token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.operatorId").value(second.id()))
            .andReturn();
    var credentialCookies =
        verified.getResponse().getHeaders("Set-Cookie").stream()
            .filter(header -> header.startsWith(OperatorTrustedDeviceController.COOKIE_NAME + "="))
            .toList();
    // 이전 계정의 기기 쿠키는 지워지고, 새 계정의 기기 쿠키가 그 뒤에 새로 발급된다.
    assertThat(credentialCookies).hasSize(2);
    assertThat(credentialCookies.get(0)).contains("Max-Age=0");
    assertThat(credentialCookies.get(1)).doesNotContain("Max-Age=0");
    refresh(token, AGENT, 401);
  }

  @Test
  void kakaoAndTotpLoginStartsTheStepUpWindowButARestoredSessionDoesNot() throws Exception {
    Operator operator = createOperator("71123099", "로그인 운영자", OperatorRole.OPS);
    OpsStart oauth = startOps("/api/ops/auth/kakao/start");
    MvcResult callback =
        mockMvc
            .perform(
                get("/api/ops/auth/kakao/callback")
                    .cookie(oauth.cookie())
                    .param("code", operator.kakaoKey())
                    .param("state", oauth.state()))
            .andExpect(status().isFound())
            .andReturn();
    Cookie pending = opsCookieOf(callback);
    assertThat(pending).isNotNull();
    MvcResult verified =
        mockMvc
            .perform(
                jsonPost(
                        "/api/ops/auth/mfa/verify",
                        "{\"otpCode\":\"" + otp(operator) + "\"}",
                        pending)
                    .header("User-Agent", AGENT))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.operatorId").value(operator.id()))
            .andReturn();
    // TOTP를 통과한 직후 서버가 이 기기를 신뢰 기기로 자동 등록하고 갱신 쿠키를 내려준다.
    Cookie autoEnrolled = refreshCookie(verified);
    assertThat(autoEnrolled.isHttpOnly()).isTrue();
    assertThat(autoEnrolled.getSecure()).isTrue();
    assertThat(autoEnrolled.getMaxAge()).isPositive();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT label FROM operator_trusted_device WHERE operator_account_id = ?",
                String.class,
                operator.id()))
        .startsWith("자동 등록");
    MvcResult restored = refresh(autoEnrolled, AGENT, 204);
    assertError(
        mockMvc.perform(
            jsonPost(DEVICES, "{\"label\":\"Other\"}", opsCookieOf(restored))
                .header("User-Agent", AGENT)),
        ErrorCode.STEP_UP_REQUIRED);
  }

  private Cookie enroll(Operator operator, Cookie access) throws Exception {
    mockMvc
        .perform(
            jsonPost("/api/ops/auth/step-up", "{\"otpCode\":\"" + otp(operator) + "\"}", access))
        .andExpect(status().isOk());
    MvcResult result =
        mockMvc
            .perform(jsonPost(DEVICES, "{\"label\":\"Desk\"}", access).header("User-Agent", AGENT))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$[0].label").value("Desk"))
            .andReturn();
    Cookie cookie = refreshCookie(result);
    assertThat(cookie.isHttpOnly()).isTrue();
    assertThat(cookie.getSecure()).isTrue();
    assertThat(cookie.getPath()).isEqualTo("/");
    assertThat(cookie.getMaxAge()).isPositive();
    assertThat(cookie.getAttribute("SameSite")).isEqualTo("Strict");
    return cookie;
  }

  private MvcResult refresh(Cookie token, String agent, int expected) throws Exception {
    return mockMvc
        .perform(withCsrf(post(REFRESH).cookie(token).header("User-Agent", agent)))
        .andExpect(status().is(expected))
        .andReturn();
  }

  private Cookie refreshCookie(MvcResult result) {
    Cookie cookie = result.getResponse().getCookie(OperatorTrustedDeviceController.COOKIE_NAME);
    assertThat(cookie).isNotNull();
    return cookie;
  }
}
