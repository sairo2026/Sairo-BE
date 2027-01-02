package com.sairo.be.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.global.port.stub.StubKakaoUnlink;
import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.global.port.stub.StubSmsSender;
import com.sairo.be.support.fixture.AppUserBuilder;
import com.sairo.be.support.fixture.TermsFixtures;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.session.SessionRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SuppressWarnings({"rawtypes", "unchecked"})
public abstract class AuthIntegrationTestBase {

  protected static final String PASSWORD = "sairo-pw-26";

  @Autowired protected MockMvc mockMvc;
  @Autowired protected JdbcTemplate jdbcTemplate;
  @Autowired protected StringRedisTemplate redisTemplate;
  @Autowired protected AppUserRepository appUserRepository;
  @Autowired protected StubMailSender mailSender;
  @Autowired protected StubSmsSender smsSender;
  @Autowired protected StubKakaoUnlink kakaoUnlink;
  @Autowired protected SessionRepository sessionRepository;

  protected AuthFlowSupport flow;
  protected SessionTestSupport sessions;

  @BeforeEach
  void resetAuthState() {
    new DatabaseCleaner(jdbcTemplate, redisTemplate).clean();
    TaskViewCheck.turnOn(jdbcTemplate);
    mailSender.clear();
    smsSender.clear();
    kakaoUnlink.clear();
    TermsFixtures.seedSignupTerms(jdbcTemplate);
    flow = new AuthFlowSupport(mockMvc, mailSender, smsSender);
    sessions = new SessionTestSupport(sessionRepository);
  }

  @AfterEach
  void taskViewsStayConsistent() {
    TaskViewCheck.assertConsistent(jdbcTemplate);
  }

  protected AppUser saveEmailUser(String email, String phone) {
    return appUserRepository.saveAndFlush(
        AppUserBuilder.anAppUser().emailLogin(email, PASSWORD).phone(phone).name("김회원").build());
  }

  protected Cookie login(String email, String password) throws Exception {
    MvcResult result =
        mockMvc
            .perform(
                AuthFlowSupport.jsonPost(
                    "/api/auth/login",
                    "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
    Cookie cookie = AuthFlowSupport.sessionCookie(result);
    assertThat(cookie).as("로그인 세션 쿠키").isNotNull();
    return cookie;
  }

  protected String signupBody(
      String emailTicket, String phoneTicket, String password, String name, String terms) {
    return "{\"verifiedEmailTicket\":\""
        + emailTicket
        + "\",\"verifiedPhoneTicket\":\""
        + phoneTicket
        + "\",\"password\":"
        + quote(password)
        + ",\"displayName\":"
        + quote(name)
        + ",\"agreedTerms\":"
        + terms
        + "}";
  }

  protected static String requiredTerms() {
    return "[{\"termsCode\":\"TOS\",\"version\":\"2026-09-01\"}]";
  }

  protected static String allTerms() {
    return "[{\"termsCode\":\"TOS\",\"version\":\"2026-09-01\"},"
        + "{\"termsCode\":\"MARKETING\",\"version\":\"2026-09-01\"}]";
  }

  protected static String quote(String value) {
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }

  protected String sessionIdOf(Cookie cookie) {
    return new String(
        java.util.Base64.getDecoder().decode(cookie.getValue()),
        java.nio.charset.StandardCharsets.UTF_8);
  }

  protected void setSessionAttribute(Cookie cookie, String name, Object value) {
    org.springframework.session.Session stored =
        (org.springframework.session.Session) sessionRepository.findById(sessionIdOf(cookie));
    stored.setAttribute(name, value);
    sessionRepository.save(stored);
  }

  protected void grantStepUp(Cookie cookie) {
    setSessionAttribute(
        cookie,
        com.sairo.be.global.security.StepUpState.STEP_UP_UNTIL_ATTRIBUTE,
        java.time.Instant.now().plusSeconds(300));
  }

  protected Object sessionAttribute(Cookie cookie, String name) {
    org.springframework.session.Session stored =
        (org.springframework.session.Session) sessionRepository.findById(sessionIdOf(cookie));
    return stored == null ? null : stored.getAttribute(name);
  }

  protected Cookie kakaoSessionFor(com.sairo.be.domain.auth.entity.AppUser user) {
    String sessionId =
        sessions.createMemberSession(
            new com.sairo.be.global.security.StaffPrincipal(
                user.getId(), null, null, user.getName(), null),
            java.time.Instant.now(),
            java.time.Instant.now());
    return sessions.cookie(sessionId);
  }
}
