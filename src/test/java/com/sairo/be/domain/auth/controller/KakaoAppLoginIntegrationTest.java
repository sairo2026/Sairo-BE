package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.SessionEpoch;
import com.sairo.be.global.security.SessionTerminator;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.IssuedSession;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@IntegrationTest
@TestPropertySource(
    properties = "sairo.kakao.app-return-uris=sairo-test://auth/kakao,https://app.example.com/auth")
class KakaoAppLoginIntegrationTest extends PropertyIntegrationTestBase {

  private static final String APP_URI = "sairo-test://auth/kakao";

  @Autowired private SessionTerminator sessionTerminator;
  @Autowired private SessionEpoch sessionEpoch;
  private static final String FRONT = "http://localhost:3000";
  private static final String VERIFIER = "test-verifier-".repeat(4);
  private static final String CODE_KEY_PATTERN = "sairo:app-login-code:*";
  private static final Pattern STATE = Pattern.compile("state=([A-Za-z0-9_.-]+)");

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
    IssuedSession.assertOwnedBy(
        mockMvc,
        exchanged,
        AuthFlowSupport.json(exchanged).get("access"),
        200,
        staff.user().getId());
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
  void 카카오가_거절하면_앱_복귀_주소로_실패를_알리고_모르는_state는_웹_실패_화면으로_보내며_코드를_만들지_않는다() throws Exception {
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
        .isEqualTo(FRONT + "/login?error=auth_failed");
    assertThat(codeKeys()).isEmpty();
  }

  @Test
  void 같은_브라우저에서_앱_시작을_거듭해도_콜백은_각_상태에_묶인_복귀_주소와_챌린지만_쓴다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    String otherUri = "https://app.example.com/auth";
    String otherVerifier = "other-verifier-".repeat(4);
    Started first = startApp();
    Started second =
        start(
            startRequest("app", challengeOf(otherVerifier), otherUri, null).cookie(first.cookie()),
            first.cookie());
    assertThat(second.cookie().getValue()).isEqualTo(first.cookie().getValue());
    assertThat(second.state()).isNotEqualTo(first.state());

    MvcResult firstCallback = callback(first, staff.user().getKakaoProviderKey());
    MvcResult secondCallback = callback(second, staff.user().getKakaoProviderKey());

    String firstCode = issuedCode(firstCallback);
    String secondLocation = secondCallback.getResponse().getHeader("Location");
    assertThat(secondLocation).startsWith(otherUri + "?code=");
    String secondCode = secondLocation.substring((otherUri + "?code=").length());
    assertThat(exchange(firstCode, otherVerifier).getResponse().getStatus()).isEqualTo(401);
    assertThat(exchange(secondCode, VERIFIER).getResponse().getStatus()).isEqualTo(401);
  }

  @Test
  void 앱_시작_뒤_웹_시작을_해도_앱_콜백은_앱_맥락으로_웹_콜백은_웹_맥락으로_처리된다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    Started appStart = startApp();
    Started webStart =
        start(get("/api/auth/kakao/start").cookie(appStart.cookie()), appStart.cookie());

    MvcResult appCallback = callback(appStart, staff.user().getKakaoProviderKey());
    MvcResult webCallback = callback(webStart, staff.user().getKakaoProviderKey());

    issuedCode(appCallback);
    assertThat(webCallback.getResponse().getHeader("Location")).startsWith(FRONT);
    assertThat(AuthFlowSupport.sessionCookie(webCallback)).isNotNull();
    assertThat(codeKeys()).hasSize(1);
  }

  @Test
  void 앱_상태는_앱_맥락을_담고_웹_상태는_담지_않는다() throws Exception {
    Started app = startApp();
    Started web = start(get("/api/auth/kakao/start"));

    String appValue =
        redisTemplate.opsForValue().get("sairo:oauth-state:" + HmacSupport.sha256Hex(app.state()));
    String webValue =
        redisTemplate.opsForValue().get("sairo:oauth-state:" + HmacSupport.sha256Hex(web.state()));

    assertThat(appValue).startsWith("app\n").contains(APP_URI).contains(challengeOf(VERIFIER));
    assertThat(webValue).doesNotStartWith("app").doesNotContain(APP_URI);
  }

  @Test
  void 앱_콜백이_실패해도_같은_브라우저의_기존_웹_세션은_그대로_유지된다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    Cookie web = cookieOf(staff);
    mockMvc.perform(authedGet("/api/auth/context", web)).andExpect(status().isOk());
    Started started =
        start(startRequest("app", challengeOf(VERIFIER), APP_URI, null).cookie(web), web);
    assertThat(started.status()).isEqualTo(302);

    MvcResult denied =
        mockMvc
            .perform(
                get("/api/auth/kakao/callback")
                    .cookie(web)
                    .param("error", "access_denied")
                    .param("state", started.state()))
            .andReturn();
    assertThat(denied.getResponse().getHeader("Location"))
        .isEqualTo(APP_URI + "?error=auth_failed");
    mockMvc.perform(authedGet("/api/auth/context", web)).andExpect(status().isOk());

    MvcResult unknownState =
        mockMvc
            .perform(
                get("/api/auth/kakao/callback")
                    .cookie(web)
                    .param("code", "6009009")
                    .param("state", "unknown-state"))
            .andReturn();
    assertThat(unknownState.getResponse().getHeader("Location"))
        .isEqualTo(FRONT + "/login?error=auth_failed");
    mockMvc.perform(authedGet("/api/auth/context", web)).andExpect(status().isOk());
  }

  @Test
  void 다른_브라우저가_앱_상태를_쓰면_웹_실패_화면으로_보내고_기존_웹_세션은_그대로다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    TestData.Staff bystander = kakaoStaff();
    Cookie web = cookieOf(bystander);
    Started started = startApp();

    MvcResult hijacked =
        mockMvc
            .perform(
                get("/api/auth/kakao/callback")
                    .cookie(web)
                    .param("code", staff.user().getKakaoProviderKey())
                    .param("state", started.state()))
            .andReturn();

    assertThat(hijacked.getResponse().getHeader("Location"))
        .isEqualTo(FRONT + "/login?error=auth_failed");
    assertThat(codeKeys()).isEmpty();
    mockMvc.perform(authedGet("/api/auth/context", web)).andExpect(status().isOk());
  }

  @Test
  void 앱_콜백이_성공해도_같은_브라우저의_기존_웹_세션은_무효화되지_않는다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    Cookie web = cookieOf(staff);
    Started started =
        start(startRequest("app", challengeOf(VERIFIER), APP_URI, null).cookie(web), web);

    MvcResult callback = callback(started, staff.user().getKakaoProviderKey());

    issuedCode(callback);
    mockMvc.perform(authedGet("/api/auth/context", web)).andExpect(status().isOk());
  }

  @Test
  void 앱_시작이_IP_한도를_넘으면_429이고_웹_시작은_영향받지_않는다() throws Exception {
    String challenge = challengeOf(VERIFIER);
    for (int i = 0; i < 30; i++) {
      assertThat(start(startRequest("app", challenge, APP_URI, null)).status()).isEqualTo(302);
    }

    assertError(
        mockMvc.perform(startRequest("app", challenge, APP_URI, null)), ErrorCode.RATE_LIMITED);
    assertThat(start(get("/api/auth/kakao/start")).status()).isEqualTo(302);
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
  void 사라진_앱_state의_콜백이_같은_브라우저에서_진행_중인_웹_로그인을_깨지_않는다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    Started web = start(get("/api/auth/kakao/start"));
    MvcResult expiredApp =
        mockMvc
            .perform(
                get("/api/auth/kakao/callback")
                    .cookie(web.cookie())
                    .param("code", "6009009")
                    .param("state", "app.expired-or-consumed"))
            .andReturn();
    assertThat(expiredApp.getResponse().getHeader("Location"))
        .isEqualTo(FRONT + "/login?error=auth_failed");

    MvcResult webCallback = callback(web, staff.user().getKakaoProviderKey());

    assertThat(webCallback.getResponse().getHeader("Location")).startsWith(FRONT);
    assertThat(webCallback.getResponse().getHeader("Location")).doesNotContain("error=");
    assertThat(AuthFlowSupport.sessionCookie(webCallback)).isNotNull();
  }

  @Test
  void 코드를_받은_뒤_카카오_연결이_해제되면_교환되지_않는다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    String code = issuedCode(callback(startApp(), staff.user().getKakaoProviderKey()));
    jdbcTemplate.update(
        "UPDATE app_user SET kakao_unlinked_at = now() WHERE id = ?", staff.user().getId());

    MvcResult result = exchange(code, VERIFIER);

    assertThat(result.getResponse().getStatus()).isEqualTo(401);
    assertThat(AuthFlowSupport.sessionCookie(result)).isNull();
  }

  @Test
  void 세션이_한꺼번에_끝나면_미사용_앱_로그인_코드도_교환되지_않는다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    String code = issuedCode(callback(startApp(), staff.user().getKakaoProviderKey()));
    assertThat(codeKeys()).hasSize(1);

    sessionTerminator.terminateAll(staff.user().getId());

    assertThat(codeKeys()).isEmpty();
    MvcResult result = exchange(code, VERIFIER);
    assertThat(result.getResponse().getStatus()).isEqualTo(401);
    assertThat(AuthFlowSupport.sessionCookie(result)).isNull();
  }

  @Test
  void 코드를_받은_뒤_세션_세대가_바뀌면_본문이_남아_있어도_교환되지_않는다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    String code = issuedCode(callback(startApp(), staff.user().getKakaoProviderKey()));

    sessionEpoch.advance(staff.user().getId());
    MvcResult result = exchange(code, VERIFIER);

    assertThat(result.getResponse().getStatus()).isEqualTo(401);
    assertThat(AuthFlowSupport.sessionCookie(result)).isNull();
  }

  @Test
  void 세션_세대가_그대로면_교환되고_이후_전체_종료는_그_세션을_끝낸다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    String code = issuedCode(callback(startApp(), staff.user().getKakaoProviderKey()));

    MvcResult result = exchange(code, VERIFIER);
    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    Cookie issued = AuthFlowSupport.sessionCookie(result);
    assertThat(issued).isNotNull();

    long before = sessionEpoch.current(staff.user().getId());
    sessionTerminator.terminateAll(staff.user().getId());

    assertThat(sessionEpoch.current(staff.user().getId())).isEqualTo(before + 1);
    assertThat(
            mockMvc
                .perform(get("/api/devices").cookie(issued))
                .andReturn()
                .getResponse()
                .getStatus())
        .isEqualTo(401);
  }

  @Test
  void 연결_해제_뒤_같은_카카오로_다시_연결해도_해제_전_코드는_교환되지_않는다() throws Exception {
    TestData.Staff staff = kakaoStaff();
    String code = issuedCode(callback(startApp(), staff.user().getKakaoProviderKey()));
    long before = sessionEpoch.current(staff.user().getId());

    sessionEpoch.advance(staff.user().getId());
    jdbcTemplate.update(
        "UPDATE app_user SET kakao_unlinked_at = now() WHERE id = ?", staff.user().getId());
    jdbcTemplate.update(
        "UPDATE app_user SET kakao_unlinked_at = NULL WHERE id = ?", staff.user().getId());

    MvcResult result = exchange(code, VERIFIER);

    assertThat(sessionEpoch.current(staff.user().getId())).isEqualTo(before + 1);
    assertThat(result.getResponse().getStatus()).isEqualTo(401);
    assertThat(AuthFlowSupport.sessionCookie(result)).isNull();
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
