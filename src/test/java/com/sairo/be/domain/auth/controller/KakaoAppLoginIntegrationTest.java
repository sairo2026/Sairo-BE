package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@IntegrationTest
@TestPropertySource(
    properties = "sairo.kakao.app-return-uris=sairo-test://auth/kakao,https://app.example.com/auth")
class KakaoAppLoginIntegrationTest extends PropertyIntegrationTestBase {

  private static final String APP_URI = "sairo-test://auth/kakao";
  private static final String FRONT = "http://localhost:3000";
  private static final String VERIFIER = "test-verifier-".repeat(4);
  private static final String CODE_KEY_PATTERN = "sairo:app-login-code:*";
  private static final Pattern STATE = Pattern.compile("state=([A-Za-z0-9_-]+)");

  private record Started(Cookie cookie, String state, int status, String location) {}

  private static String challengeOf(String verifier) throws Exception {
    byte[] digest =
        MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
  }

  private MockHttpServletRequestBuilder startRequest(
      String client, String challenge, String redirect, String purpose) {
    MockHttpServletRequestBuilder builder = get("/api/auth/kakao/start");
    if (client != null) {
      builder.param("client", client);
    }
    if (challenge != null) {
      builder.param("codeChallenge", challenge);
    }
    if (redirect != null) {
      builder.param("appRedirect", redirect);
    }
    if (purpose != null) {
      builder.param("purpose", purpose);
    }
    return builder;
  }

  private Started start(MockHttpServletRequestBuilder builder) throws Exception {
    return start(builder, null);
  }

  private Started start(MockHttpServletRequestBuilder builder, Cookie existing) throws Exception {
    MvcResult result = mockMvc.perform(builder).andReturn();
    String location = result.getResponse().getHeader("Location");
    Matcher matcher = STATE.matcher(location == null ? "" : location);
    Cookie issued = AuthFlowSupport.sessionCookie(result);
    return new Started(
        issued != null ? issued : existing,
        matcher.find() ? matcher.group(1) : null,
        result.getResponse().getStatus(),
        location);
  }

  private Started startApp() throws Exception {
    return start(startRequest("app", challengeOf(VERIFIER), APP_URI, null));
  }

  private MvcResult callback(Started started, String kakaoCode) throws Exception {
    MockHttpServletRequestBuilder builder =
        get("/api/auth/kakao/callback").param("code", kakaoCode).param("state", started.state());
    if (started.cookie() != null) {
      builder.cookie(started.cookie());
    }
    return mockMvc.perform(builder).andReturn();
  }

  private String issuedCode(MvcResult callback) {
    String location = callback.getResponse().getHeader("Location");
    assertThat(location).startsWith(APP_URI + "?code=");
    String code = location.substring((APP_URI + "?code=").length());
    assertThat(code).matches("[A-Za-z0-9_-]{43}");
    return code;
  }

  private MvcResult exchange(String code, String verifier) throws Exception {
    return mockMvc
        .perform(
            jsonPost(
                "/api/auth/app-session",
                "{\"code\":\"" + code + "\",\"codeVerifier\":\"" + verifier + "\"}"))
        .andReturn();
  }

  private TestData.Staff kakaoStaff() {
    return newStaff(OfficeMembershipRole.AGENT);
  }

  private Set<String> codeKeys() {
    Set<String> keys = redisTemplate.keys(CODE_KEY_PATTERN);
    return keys == null ? Set.of() : keys;
  }

  private Set<String> stateKeys() {
    Set<String> keys = redisTemplate.keys("sairo:oauth-state:*");
    return keys == null ? Set.of() : keys;
  }

  @Test
  void 시작부터_교환까지_왕복하면_앱이_세션_쿠키를_받고_브라우저는_인증되지_않는다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    Started started = startApp();
    assertThat(started.status()).isEqualTo(302);
    assertThat(started.location()).startsWith("https://kauth.stub.invalid/");

    MvcResult callback = callback(started, staff.user().getKakaoProviderKey());

    assertThat(callback.getResponse().getStatus()).isEqualTo(302);
    assertThat(callback.getResponse().getHeader("Cache-Control")).contains("no-store");
    String code = issuedCode(callback);
    Cookie browserCookie = AuthFlowSupport.sessionCookie(callback);
    for (Cookie cookie : new Cookie[] {started.cookie(), browserCookie}) {
      if (cookie != null) {
        assertError(
            mockMvc.perform(authedGet("/api/auth/context", cookie)), ErrorCode.UNAUTHENTICATED);
      }
    }
    Set<String> keys = codeKeys();
    assertThat(keys).hasSize(1);
    String key = keys.iterator().next();
    assertThat(key).doesNotContain(code);
    assertThat(redisTemplate.getExpire(key)).isBetween(1L, 60L);
    assertThat(redisTemplate.opsForValue().get(key)).doesNotContain(VERIFIER).doesNotContain(code);

    MvcResult exchanged = exchange(code, VERIFIER);

    assertThat(exchanged.getResponse().getStatus()).isEqualTo(200);
    Cookie appCookie = AuthFlowSupport.sessionCookie(exchanged);
    assertThat(appCookie).isNotNull();
    assertThat(appCookie.getValue()).isNotEqualTo(started.cookie().getValue());
    assertThat(AuthFlowSupport.json(exchanged).get("access").get("officeId").longValue())
        .isEqualTo(staff.office().getId());
    assertThat(AuthFlowSupport.json(exchanged).has("signupCompleted")).isTrue();
    mockMvc.perform(authedGet("/api/auth/context", appCookie)).andExpect(status().isOk());
    assertThat(codeKeys()).isEmpty();
  }

  @Test
  void 코드는_한_번만_쓸_수_있다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    String code = issuedCode(callback(startApp(), staff.user().getKakaoProviderKey()));

    assertThat(exchange(code, VERIFIER).getResponse().getStatus()).isEqualTo(200);

    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/auth/app-session",
                "{\"code\":\"" + code + "\",\"codeVerifier\":\"" + VERIFIER + "\"}")),
        ErrorCode.APP_LOGIN_CODE_INVALID);
  }

  @Test
  void verifier가_다르면_거절하고_코드는_소멸한다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    String code = issuedCode(callback(startApp(), staff.user().getKakaoProviderKey()));

    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/auth/app-session",
                "{\"code\":\""
                    + code
                    + "\",\"codeVerifier\":\""
                    + "other-verifier-".repeat(4)
                    + "\"}")),
        ErrorCode.APP_LOGIN_CODE_INVALID);

    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/auth/app-session",
                "{\"code\":\"" + code + "\",\"codeVerifier\":\"" + VERIFIER + "\"}")),
        ErrorCode.APP_LOGIN_CODE_INVALID);
  }

  @Test
  void 만료됐거나_모르는_코드는_같은_오류다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    String code = issuedCode(callback(startApp(), staff.user().getKakaoProviderKey()));
    String key = codeKeys().iterator().next();
    redisTemplate.delete(key);

    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/auth/app-session",
                "{\"code\":\"" + code + "\",\"codeVerifier\":\"" + VERIFIER + "\"}")),
        ErrorCode.APP_LOGIN_CODE_INVALID);
    for (String bad : List.of("a".repeat(43), "short", "!".repeat(43), "")) {
      assertError(
          mockMvc.perform(
              jsonPost(
                  "/api/auth/app-session",
                  "{\"code\":\"" + bad + "\",\"codeVerifier\":\"" + VERIFIER + "\"}")),
          ErrorCode.APP_LOGIN_CODE_INVALID);
    }
  }

  @Test
  void 형식이_틀린_verifier는_같은_오류이고_코드는_소멸한다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    String code = issuedCode(callback(startApp(), staff.user().getKakaoProviderKey()));

    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/auth/app-session",
                "{\"code\":\"" + code + "\",\"codeVerifier\":\"too-short\"}")),
        ErrorCode.APP_LOGIN_CODE_INVALID);

    assertThat(codeKeys()).isEmpty();
  }

  @Test
  void 본문이_비었거나_너무_길면_400이다() throws Exception {
    assertError(
        mockMvc.perform(jsonPost("/api/auth/app-session", "{}")), ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/auth/app-session",
                "{\"code\":\"" + "a".repeat(201) + "\",\"codeVerifier\":\"" + VERIFIER + "\"}")),
        ErrorCode.INVALID_REQUEST);
  }

  @Test
  void 교환은_CSRF_헤더가_없으면_403이다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    String code = issuedCode(callback(startApp(), staff.user().getKakaoProviderKey()));

    assertError(
        mockMvc.perform(
            post("/api/auth/app-session")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\":\"" + code + "\",\"codeVerifier\":\"" + VERIFIER + "\"}")),
        ErrorCode.FORBIDDEN);

    assertThat(codeKeys()).hasSize(1);
    assertThat(exchange(code, VERIFIER).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void 허용_목록_밖_복귀_주소는_시작_단계에서_거절하고_상태를_만들지_않는다() throws Exception {
    String challenge = challengeOf(VERIFIER);
    List<String> rejected =
        List.of(
            "sairo-test://auth/kakao/",
            "SAIRO-TEST://auth/kakao",
            "sairo-test://auth/kakao?x=1",
            "sairo-test://auth/kakao#a",
            "sairo-test://auth",
            "sairo-test://auth/kakao2",
            "sairo-test://evil/kakao",
            "https://app.example.com/auth/",
            "https://app.example.com.evil.example/auth",
            "https://evil.example.com/auth",
            "http://app.example.com/auth",
            "javascript:alert(1)",
            "data:text/html,x",
            " sairo-test://auth/kakao",
            "");
    for (String redirect : rejected) {
      assertError(
          mockMvc.perform(startRequest("app", challenge, redirect, null)),
          ErrorCode.INVALID_REQUEST);
    }
    assertError(
        mockMvc.perform(startRequest("app", challenge, null, null)), ErrorCode.INVALID_REQUEST);
    assertThat(stateKeys()).isEmpty();
  }

  @Test
  void 허용된_두_복귀_주소는_모두_시작할_수_있다() throws Exception {
    String challenge = challengeOf(VERIFIER);

    assertThat(start(startRequest("app", challenge, APP_URI, null)).status()).isEqualTo(302);
    assertThat(start(startRequest("app", challenge, "https://app.example.com/auth", null)).status())
        .isEqualTo(302);
  }

  @Test
  void 챌린지_형식이_틀리면_거절한다() throws Exception {
    String valid = challengeOf(VERIFIER);
    List<String> invalid =
        List.of(
            valid.substring(1),
            valid + "A",
            valid.substring(1) + "+",
            valid.substring(1) + "=",
            valid.substring(1) + " ",
            "");
    for (String challenge : invalid) {
      assertError(
          mockMvc.perform(startRequest("app", challenge, APP_URI, null)),
          ErrorCode.INVALID_REQUEST);
    }
    assertError(
        mockMvc.perform(startRequest("app", null, APP_URI, null)), ErrorCode.INVALID_REQUEST);
    assertThat(stateKeys()).isEmpty();
  }

  @Test
  void client_규칙을_어기면_거절한다() throws Exception {
    String challenge = challengeOf(VERIFIER);

    assertError(
        mockMvc.perform(startRequest("web", challenge, APP_URI, null)), ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(startRequest("APP", challenge, APP_URI, null)), ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(startRequest(null, challenge, APP_URI, null)), ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(startRequest(null, challenge, null, null)), ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(startRequest(null, null, APP_URI, null)), ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(startRequest("app", challenge, APP_URI, "GRANT")),
        ErrorCode.INVALID_REQUEST);
    assertThat(stateKeys()).isEmpty();
  }

  @Test
  void 카카오가_거절하거나_state가_틀리면_앱_복귀_주소로_실패를_알리고_코드를_만들지_않는다() throws Exception {
    Started started = startApp();

    MvcResult denied =
        mockMvc
            .perform(
                get("/api/auth/kakao/callback")
                    .cookie(started.cookie())
                    .param("error", "access_denied")
                    .param("state", started.state()))
            .andReturn();

    assertThat(denied.getResponse().getStatus()).isEqualTo(302);
    assertThat(denied.getResponse().getHeader("Location"))
        .isEqualTo(APP_URI + "?error=auth_failed");

    Started second = startApp();
    MvcResult mismatch =
        mockMvc
            .perform(
                get("/api/auth/kakao/callback")
                    .cookie(second.cookie())
                    .param("code", "6009009")
                    .param("state", "wrong-state"))
            .andReturn();
    assertThat(mismatch.getResponse().getHeader("Location"))
        .isEqualTo(APP_URI + "?error=auth_failed");
    assertThat(codeKeys()).isEmpty();
  }

  @Test
  void 정지된_계정은_앱_복귀_주소로_실패를_알린다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        staff.user().getId());

    MvcResult callback = callback(startApp(), staff.user().getKakaoProviderKey());

    assertThat(callback.getResponse().getHeader("Location"))
        .isEqualTo(APP_URI + "?error=auth_failed");
    assertThat(codeKeys()).isEmpty();
  }

  @Test
  void 교환_시점에_계정이_비활성이면_세션을_주지_않는다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    String code = issuedCode(callback(startApp(), staff.user().getKakaoProviderKey()));
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        staff.user().getId());

    MvcResult result = exchange(code, VERIFIER);

    assertThat(result.getResponse().getStatus()).isEqualTo(401);
    assertThat(AuthFlowSupport.sessionCookie(result)).isNull();
  }

  @Test
  void 시작한_브라우저_세션이_없으면_앱으로_돌아가지_않고_웹_실패_화면으로_간다() throws Exception {
    Started started = startApp();

    MvcResult result =
        mockMvc
            .perform(
                get("/api/auth/kakao/callback")
                    .param("code", "6001001")
                    .param("state", started.state()))
            .andReturn();

    assertThat(result.getResponse().getHeader("Location"))
        .isEqualTo(FRONT + "/login?error=auth_failed");
    assertThat(codeKeys()).isEmpty();
  }

  @Test
  void 앱_시작_뒤_같은_브라우저에서_웹_로그인을_해도_앱_흐름으로_처리되지_않는다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    Started appStart = startApp();
    Started webStart =
        start(get("/api/auth/kakao/start").cookie(appStart.cookie()), appStart.cookie());
    assertThat(webStart.status()).isEqualTo(302);

    MvcResult callback = callback(webStart, staff.user().getKakaoProviderKey());

    assertThat(callback.getResponse().getHeader("Location")).startsWith(FRONT);
    assertThat(codeKeys()).isEmpty();
    Cookie session = AuthFlowSupport.sessionCookie(callback);
    assertThat(session).isNotNull();
    mockMvc.perform(authedGet("/api/auth/context", session)).andExpect(status().isOk());
  }

  @Test
  void 웹_카카오_로그인은_이전과_같이_세션_쿠키를_주고_웹_주소로_이동한다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    Started webStart = start(get("/api/auth/kakao/start"));

    MvcResult callback = callback(webStart, staff.user().getKakaoProviderKey());

    assertThat(callback.getResponse().getHeader("Location")).startsWith(FRONT);
    assertThat(AuthFlowSupport.sessionCookie(callback)).isNotNull();
    assertThat(codeKeys()).isEmpty();
  }

  @Test
  void 교환_요청이_한도를_넘으면_429다() throws Exception {
    for (int i = 0; i < 20; i++) {
      assertThat(exchange("a".repeat(43), VERIFIER).getResponse().getStatus()).isEqualTo(401);
    }

    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/auth/app-session",
                "{\"code\":\"" + "a".repeat(43) + "\",\"codeVerifier\":\"" + VERIFIER + "\"}")),
        ErrorCode.RATE_LIMITED);
  }

  @Test
  void 응답과_Location에_verifier가_담기지_않는다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    MvcResult callback = callback(startApp(), staff.user().getKakaoProviderKey());
    String code = issuedCode(callback);

    MvcResult exchanged = exchange(code, VERIFIER);

    assertThat(callback.getResponse().getHeader("Location")).doesNotContain(VERIFIER);
    assertThat(exchanged.getResponse().getContentAsString())
        .doesNotContain(VERIFIER)
        .doesNotContain(code);
    mockMvc
        .perform(authedGet("/api/auth/context", AuthFlowSupport.sessionCookie(exchanged)))
        .andExpect(status().isOk());
  }
}
