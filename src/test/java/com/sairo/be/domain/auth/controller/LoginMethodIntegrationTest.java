package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.AuthFlowSupport.KakaoStart;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.AppUserBuilder;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
class LoginMethodIntegrationTest extends AuthIntegrationTestBase {

  private AppUser kakaoUser(String key) {
    return appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().kakaoProviderKey(key).build());
  }

  private ResultActions unlink(String method, Cookie session) throws Exception {
    return mockMvc.perform(
        AuthFlowSupport.withCsrf(delete("/api/me/login-methods/" + method).cookie(session)));
  }

  private String linkBody(String ticket, String password) {
    return "{\"verifiedEmailTicket\":" + quote(ticket) + ",\"password\":" + quote(password) + "}";
  }

  private String emailTicketFor(Cookie session, String email) throws Exception {
    mockMvc
        .perform(
            jsonPost(
                "/api/me/login-methods/email/verification",
                "{\"email\":\"" + email + "\"}",
                session))
        .andExpect(status().isAccepted());
    String token = flow.lastMailToken(email);
    MvcResult verified =
        mockMvc
            .perform(
                jsonPost(
                    "/api/me/login-methods/email/verify", "{\"token\":\"" + token + "\"}", session))
            .andExpect(status().isOk())
            .andReturn();
    return AuthFlowSupport.json(verified).get("verifiedEmailTicket").asString();
  }

  @Test
  void 카카오_계정에_이메일을_연결하면_이메일과_비밀번호_해시를_저장하고_재인증을_소비한다() throws Exception {
    AppUser user = kakaoUser("8001001");
    Cookie session = kakaoSessionFor(user);
    String ticket = emailTicketFor(session, "link@example.com");
    grantStepUp(session);

    mockMvc
        .perform(jsonPost("/api/me/login-methods/email", linkBody(ticket, PASSWORD), session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.method").value("EMAIL"))
        .andExpect(jsonPath("$.linked").value(true));

    Map<String, Object> row =
        jdbcTemplate.queryForMap("SELECT email, password_hash, email_verified_at FROM app_user");
    assertThat(row.get("email")).isEqualTo("link@example.com");
    assertThat((String) row.get("password_hash")).startsWith("$2");
    assertThat(row.get("email_verified_at")).isNotNull();
    assertThat(sessionAttribute(session, StepUpState.STEP_UP_UNTIL_ATTRIBUTE)).isNull();
    mockMvc
        .perform(get("/api/me").cookie(session))
        .andExpect(jsonPath("$.loginMethods.length()").value(2));
    assertThat(login("link@example.com", PASSWORD)).isNotNull();
  }

  @Test
  void 재인증이_없으면_이메일_연결은_401_STEP_UP_REQUIRED다() throws Exception {
    Cookie session = kakaoSessionFor(kakaoUser("8001002"));
    String ticket = emailTicketFor(session, "link@example.com");

    assertError(
        mockMvc.perform(
            jsonPost("/api/me/login-methods/email", linkBody(ticket, PASSWORD), session)),
        ErrorCode.STEP_UP_REQUIRED);
  }

  @Test
  void 재인증은_한_번만_쓸_수_있다() throws Exception {
    Cookie session = kakaoSessionFor(kakaoUser("8001003"));
    String ticket = emailTicketFor(session, "link@example.com");
    grantStepUp(session);
    mockMvc.perform(jsonPost("/api/me/login-methods/email", linkBody(ticket, PASSWORD), session));

    assertError(unlink("email", session), ErrorCode.STEP_UP_REQUIRED);
  }

  @Test
  void 이메일_연결_비밀번호는_코드_포인트_8자에서_12자_정책을_따른다() throws Exception {
    Cookie session = kakaoSessionFor(kakaoUser("8001004"));
    String ticket = emailTicketFor(session, "link@example.com");
    grantStepUp(session);

    assertFieldError(
        mockMvc.perform(
            jsonPost("/api/me/login-methods/email", linkBody(ticket, "short"), session)),
        "password",
        "TOO_SHORT");
    assertFieldError(
        mockMvc.perform(
            jsonPost("/api/me/login-methods/email", linkBody(ticket, "😀".repeat(13)), session)),
        "password",
        "TOO_LONG");
    assertFieldError(
        mockMvc.perform(
            jsonPost("/api/me/login-methods/email", linkBody(ticket, " ".repeat(8)), session)),
        "password",
        "REQUIRED");
    mockMvc
        .perform(jsonPost("/api/me/login-methods/email", linkBody(ticket, "😀".repeat(8)), session))
        .andExpect(status().isOk());
  }

  @Test
  void 이미_가입된_이메일도_인증_링크_발송은_같은_응답이고_연결할_때_409다() throws Exception {
    AppUser taken = saveEmailUser("taken@example.com", null);
    jdbcTemplate.update(
        "INSERT INTO support_inquiry (requester_user_id, category, status, content,"
            + " response_due_at) VALUES (?, 'AUTH', 'OPEN', '내용', now())",
        taken.getId());
    Cookie session = kakaoSessionFor(kakaoUser("8001005"));

    String unknown = sendLinkResponse(session, "talks@example.com");
    String registered = sendLinkResponse(session, "taken@example.com");

    assertThat(registered).isEqualTo(unknown).contains("\"maskedEmail\":\"ta***@example.com\"");
    String ticket = verifyLink(session, "taken@example.com");
    grantStepUp(session);
    assertError(
            mockMvc.perform(
                jsonPost("/api/me/login-methods/email", linkBody(ticket, PASSWORD), session)),
            ErrorCode.EMAIL_ALREADY_REGISTERED)
        .andExpect(jsonPath("$.fieldErrors").doesNotExist());
  }

  private String sendLinkResponse(Cookie session, String email) throws Exception {
    return mockMvc
        .perform(
            jsonPost(
                "/api/me/login-methods/email/verification",
                "{\"email\":\"" + email + "\"}",
                session))
        .andExpect(status().isAccepted())
        .andReturn()
        .getResponse()
        .getContentAsString()
        .replaceFirst("\"statusTicket\":\"[^\"]+\"", "\"statusTicket\":\"\"");
  }

  private String verifyLink(Cookie session, String email) throws Exception {
    String body = "{\"token\":\"" + flow.lastMailToken(email) + "\"}";
    MvcResult verified =
        mockMvc
            .perform(jsonPost("/api/me/login-methods/email/verify", body, session))
            .andExpect(status().isOk())
            .andReturn();
    return AuthFlowSupport.json(verified).get("verifiedEmailTicket").asString();
  }

  @Test
  void 로그인수단을_연결한_시각을_내_정보에_주고_해제하면_비운다() throws Exception {
    AppUser user = kakaoUser("8001020");
    Cookie session = kakaoSessionFor(user);
    mockMvc
        .perform(get("/api/me").cookie(session))
        .andExpect(jsonPath("$.kakaoLinked").value(true))
        .andExpect(jsonPath("$.kakaoLinkedAt").isNotEmpty())
        .andExpect(jsonPath("$.emailLinked").value(false))
        .andExpect(jsonPath("$.emailLinkedAt").isEmpty());

    String ticket = emailTicketFor(session, "link@example.com");
    grantStepUp(session);
    mockMvc
        .perform(jsonPost("/api/me/login-methods/email", linkBody(ticket, PASSWORD), session))
        .andExpect(status().isOk());
    mockMvc
        .perform(get("/api/me").cookie(session))
        .andExpect(jsonPath("$.emailLinked").value(true))
        .andExpect(jsonPath("$.emailLinkedAt").isNotEmpty())
        .andExpect(jsonPath("$.kakaoLinkedAt").isNotEmpty());

    grantStepUp(session);
    unlink("email", session).andExpect(status().is2xxSuccessful());
    mockMvc
        .perform(get("/api/me").cookie(session))
        .andExpect(jsonPath("$.emailLinked").value(false))
        .andExpect(jsonPath("$.emailLinkedAt").isEmpty())
        .andExpect(jsonPath("$.kakaoLinkedAt").isNotEmpty());
  }

  @Test
  void 연결_시각을_기록하기_전에_만든_계정은_연결_여부만_알리고_시각은_비운다() throws Exception {
    AppUser user = saveEmailUser("agent@example.com", null);
    jdbcTemplate.update("UPDATE app_user SET email_linked_at = NULL WHERE id = ?", user.getId());

    mockMvc
        .perform(get("/api/me").cookie(login("agent@example.com", PASSWORD)))
        .andExpect(jsonPath("$.emailLinked").value(true))
        .andExpect(jsonPath("$.emailLinkedAt").isEmpty());
  }

  @Test
  void 예전_서버가_연결을_풀거나_다시_맺으면_지난_연결_시각을_보이지_않는다() throws Exception {
    long id = bothLogins("8001030", "old@example.com");
    Map<String, Object> before = links(id);
    Object verifiedAt = before.get("email_verified_at");
    Object hash = before.get("password_hash");

    String email = "update app_user set email=?,email_verified_at=?,password_hash=? where id=?";
    jdbcTemplate.update(email, null, null, null, id);
    assertThat(links(id)).containsEntry("email_linked_at", null);
    assertThat(links(id)).containsEntry("kakao_linked_at", before.get("kakao_linked_at"));
    jdbcTemplate.update(email, "old@example.com", verifiedAt, hash, id);
    mockMvc
        .perform(get("/api/me").cookie(login("old@example.com", PASSWORD)))
        .andExpect(jsonPath("$.emailLinked").value(true))
        .andExpect(jsonPath("$.emailLinkedAt").isEmpty())
        .andExpect(jsonPath("$.kakaoLinkedAt").isNotEmpty());

    jdbcTemplate.update("update app_user set kakao_unlinked_at=? where id=?", verifiedAt, id);
    assertThat(links(id)).containsEntry("kakao_linked_at", null);
    jdbcTemplate.update("update app_user set kakao_unlinked_at=? where id=?", null, id);
    mockMvc
        .perform(get("/api/me").cookie(login("old@example.com", PASSWORD)))
        .andExpect(jsonPath("$.kakaoLinked").value(true))
        .andExpect(jsonPath("$.kakaoLinkedAt").isEmpty());

    long other = bothLogins("8001031", "other@example.com");
    jdbcTemplate.update("update app_user set kakao_provider_key=? where id=?", null, other);
    assertThat(links(other)).containsEntry("kakao_linked_at", null);
    jdbcTemplate.update("update app_user set kakao_provider_key=? where id=?", "8001031", other);
    assertThat(links(other)).containsEntry("kakao_linked_at", null);
  }

  @Test
  void 예전_서버가_탈퇴한_회원을_파기해도_연결_시각이_남지_않는다() {
    long id = bothLogins("8001032", "gone@example.com");
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", id);
    int updated =
        jdbcTemplate.update(
            "UPDATE app_user SET email = NULL, password_hash = NULL, email_verified_at ="
                + " NULL, kakao_reference_email = NULL, phone = NULL, phone_verified_at ="
                + " NULL, kakao_provider_key = 'deleted-' || id, name = '탈퇴한 구성원',"
                + " failed_login_locked_until = NULL WHERE id = ? AND account_status ="
                + " 'WITHDRAWN'",
            id);
    assertThat(updated).isEqualTo(1);
    assertThat(links(id))
        .containsEntry("email_linked_at", null)
        .containsEntry("kakao_linked_at", null);
  }

  @Test
  void 연결을_바꾸지_않은_변경과_새_서버의_연결은_시각을_그대로_둔다() {
    long id = bothLogins("8001033", "keep@example.com");
    Map<String, Object> before = links(id);
    jdbcTemplate.update(
        "update app_user set failed_login_count=?,password_hash=? where id=?", 3, "$2a$x", id);
    jdbcTemplate.update(
        "update app_user set email=?,email_verified_at=now() where id=?", "moved@example.com", id);
    assertThat(links(id))
        .containsEntry("email_linked_at", before.get("email_linked_at"))
        .containsEntry("kakao_linked_at", before.get("kakao_linked_at"));

    Instant relinked = Instant.parse("2026-12-30T01:02:03Z");
    AppUser user = appUserRepository.findById(id).orElseThrow();
    user.unlinkEmail();
    user = appUserRepository.saveAndFlush(user);
    user.linkEmail("again@example.com", "$2a$y", relinked);
    user = appUserRepository.saveAndFlush(user);
    user.applyKakaoUnlinkedByProvider(relinked.minusSeconds(60));
    user = appUserRepository.saveAndFlush(user);
    assertThat(links(id)).containsEntry("kakao_linked_at", null);
    user.linkKakao("8001034", relinked);
    appUserRepository.saveAndFlush(user);
    assertThat(appUserRepository.findById(id).orElseThrow())
        .returns(relinked, AppUser::getEmailLinkedAt)
        .returns(relinked, AppUser::getKakaoLinkedAt);
  }

  private long bothLogins(String kakaoKey, String email) {
    AppUser user = AppUserBuilder.anAppUser().emailLogin(email, PASSWORD).build();
    user.linkKakao(kakaoKey, Instant.now());
    return appUserRepository.saveAndFlush(user).getId();
  }

  private Map<String, Object> links(long id) {
    return jdbcTemplate.queryForMap(
        "SELECT email_verified_at, password_hash, email_linked_at, kakao_linked_at FROM app_user"
            + " WHERE id = ?",
        id);
  }

  @Test
  void 이미_이메일_로그인이_있으면_연결_인증_링크_발송이_409다() throws Exception {
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);

    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/me/login-methods/email/verification",
                "{\"email\":\"new@example.com\"}",
                session)),
        ErrorCode.EMAIL_ALREADY_REGISTERED);
  }

  @Test
  void 다른_회원의_티켓으로는_연결할_수_없다() throws Exception {
    Cookie owner = kakaoSessionFor(kakaoUser("8001006"));
    Cookie other = kakaoSessionFor(kakaoUser("8001007"));
    String ticket = emailTicketFor(owner, "link@example.com");
    grantStepUp(other);

    assertError(
        mockMvc.perform(jsonPost("/api/me/login-methods/email", linkBody(ticket, PASSWORD), other)),
        ErrorCode.TOKEN_INVALID);
  }

  @Test
  void 이미_쓴_연결_링크의_사유는_링크를_받은_본인에게만_보인다() throws Exception {
    Cookie owner = kakaoSessionFor(kakaoUser("8001016"));
    Cookie other = kakaoSessionFor(kakaoUser("8001017"));
    emailTicketFor(owner, "link@example.com");
    String body = "{\"token\":\"" + flow.lastMailToken("link@example.com") + "\"}";

    assertError(
            mockMvc.perform(jsonPost("/api/me/login-methods/email/verify", body, owner)),
            ErrorCode.TOKEN_INVALID)
        .andExpect(jsonPath("$.reason").value("ALREADY_USED"));
    assertError(
            mockMvc.perform(jsonPost("/api/me/login-methods/email/verify", body, other)),
            ErrorCode.TOKEN_INVALID)
        .andExpect(jsonPath("$.reason").doesNotExist());
  }

  @Test
  void 가입_목적_토큰은_연결_인증에_쓸_수_없다() throws Exception {
    Cookie session = kakaoSessionFor(kakaoUser("8001008"));
    mockMvc.perform(
        jsonPost("/api/auth/signup/email/verification", "{\"email\":\"signup@example.com\"}"));
    String token = flow.lastMailToken("signup@example.com");

    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/me/login-methods/email/verify", "{\"token\":\"" + token + "\"}", session)),
        ErrorCode.TOKEN_INVALID);
  }

  @Test
  void 이메일_계정에_카카오를_연결한다() throws Exception {
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);
    grantStepUp(session);
    KakaoStart start = flow.startKakao("/api/me/login-methods/kakao/start", session);
    assertThat(start.location()).contains("flow=LINK");

    mockMvc
        .perform(
            jsonPost(
                "/api/me/login-methods/kakao",
                "{\"code\":\"8002001\",\"state\":\"" + start.state() + "\"}",
                session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.method").value("KAKAO"))
        .andExpect(jsonPath("$.linked").value(true));

    assertThat(jdbcTemplate.queryForObject("SELECT kakao_provider_key FROM app_user", String.class))
        .isEqualTo("8002001");
    assertThat(sessionAttribute(session, StepUpState.STEP_UP_UNTIL_ATTRIBUTE)).isNull();
  }

  @Test
  void 카카오_연결_시작은_재인증이_없으면_401이다() throws Exception {
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);

    assertError(
        mockMvc.perform(get("/api/me/login-methods/kakao/start").cookie(session)),
        ErrorCode.STEP_UP_REQUIRED);
  }

  @Test
  void 이미_다른_계정에_연결된_카카오는_409다() throws Exception {
    kakaoUser("8002002");
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);
    grantStepUp(session);
    KakaoStart start = flow.startKakao("/api/me/login-methods/kakao/start", session);

    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/me/login-methods/kakao",
                "{\"code\":\"8002002\",\"state\":\"" + start.state() + "\"}",
                session)),
        ErrorCode.KAKAO_ALREADY_LINKED);
  }

  private ResultActions linkKakao(Cookie session, String code, boolean merge) throws Exception {
    grantStepUp(session);
    KakaoStart start = flow.startKakao("/api/me/login-methods/kakao/start", session);
    return mockMvc.perform(
        jsonPost(
            "/api/me/login-methods/kakao",
            "{\"code\":\""
                + code
                + "\",\"state\":\""
                + start.state()
                + "\",\"mergeUnusedAccount\":"
                + merge
                + "}",
            session));
  }

  private void assertMergeConsentRequired(ResultActions result, ErrorCode conflict)
      throws Exception {
    assertError(result, conflict)
        .andExpect(jsonPath("$.fieldErrors[0].field").value("mergeUnusedAccount"))
        .andExpect(jsonPath("$.fieldErrors[0].code").value("REQUIRED"));
  }

  private Map<String, Object> accountRow(AppUser user) {
    return jdbcTemplate.queryForMap(
        "SELECT email, kakao_provider_key, account_status FROM app_user WHERE id = ?",
        user.getId());
  }

  @Test
  void 카카오로_만든_사용하지_않은_계정은_동의한_때만_닫고_카카오를_옮긴다() throws Exception {
    AppUser unused = kakaoUser("8002010");
    Cookie unusedSession = kakaoSessionFor(unused);
    AppUser kept = saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);

    assertMergeConsentRequired(
        linkKakao(session, "8002010", false), ErrorCode.KAKAO_ALREADY_LINKED);
    assertThat(accountRow(unused)).containsEntry("account_status", "ACTIVE");

    linkKakao(session, "8002010", true)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.linked").value(true));

    assertThat(accountRow(kept))
        .containsEntry("kakao_provider_key", "8002010")
        .containsEntry("email", "agent@example.com")
        .containsEntry("account_status", "ACTIVE");
    assertThat(accountRow(unused))
        .containsEntry("kakao_provider_key", "deleted-" + unused.getId())
        .containsEntry("account_status", "WITHDRAWN");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM deletion_queue WHERE target_id = ?",
                Long.class,
                unused.getId()))
        .isEqualTo(1L);
    mockMvc.perform(get("/api/me").cookie(unusedSession)).andExpect(status().isUnauthorized());
    mockMvc.perform(get("/api/me").cookie(session)).andExpect(status().isOk());
  }

  @Test
  void 사용한_적이_있거나_다른_로그인수단이_있는_계정은_동의해도_합치지_않는다() throws Exception {
    AppUser used = kakaoUser("8002011");
    jdbcTemplate.update(
        "INSERT INTO support_inquiry (requester_user_id, category, status, content,"
            + " response_due_at) VALUES (?, 'AUTH', 'OPEN', '내용', now())",
        used.getId());
    AppUser both = kakaoUser("8002012");
    jdbcTemplate.update(
        "UPDATE app_user SET email = 'both@example.com', password_hash = 'x', email_verified_at ="
            + " now() WHERE id = ?",
        both.getId());
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);

    for (String code : new String[] {"8002011", "8002012"}) {
      assertError(linkKakao(session, code, true), ErrorCode.KAKAO_ALREADY_LINKED)
          .andExpect(jsonPath("$.fieldErrors").doesNotExist());
    }
    assertThat(accountRow(used)).containsEntry("account_status", "ACTIVE");
    assertThat(accountRow(both)).containsEntry("account_status", "ACTIVE");
  }

  @Test
  void 이메일로_만든_사용하지_않은_계정은_메일_링크로_증명하고_동의해야_합친다() throws Exception {
    AppUser unused = saveEmailUser("taken@example.com", null);
    AppUser kept = kakaoUser("8002013");
    Cookie session = kakaoSessionFor(kept);
    mockMvc
        .perform(
            jsonPost(
                "/api/me/login-methods/email/verification",
                "{\"email\":\"taken@example.com\",\"mergeUnusedAccount\":true}",
                session))
        .andExpect(status().isAccepted());
    String token = flow.lastMailToken("taken@example.com");
    String ticket =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPost(
                            "/api/me/login-methods/email/verify",
                            "{\"token\":\"" + token + "\"}",
                            session))
                    .andExpect(status().isOk())
                    .andReturn())
            .get("verifiedEmailTicket")
            .asString();
    grantStepUp(session);

    assertMergeConsentRequired(
        mockMvc.perform(
            jsonPost("/api/me/login-methods/email", linkBody(ticket, PASSWORD), session)),
        ErrorCode.EMAIL_ALREADY_REGISTERED);
    String agreed = linkBody(ticket, PASSWORD).replaceFirst("}$", ",\"mergeUnusedAccount\":true}");
    mockMvc
        .perform(jsonPost("/api/me/login-methods/email", agreed, session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.method").value("EMAIL"));

    assertThat(accountRow(kept))
        .containsEntry("email", "taken@example.com")
        .containsEntry("account_status", "ACTIVE");
    assertThat(accountRow(unused)).containsEntry("account_status", "WITHDRAWN");
    assertThat(login("taken@example.com", PASSWORD)).isNotNull();
  }

  @Test
  void 연결_콜백의_state가_틀리면_400이다() throws Exception {
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);
    grantStepUp(session);

    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/me/login-methods/kakao",
                "{\"code\":\"8002003\",\"state\":\"wrong\"}",
                session)),
        ErrorCode.INVALID_REQUEST);
  }

  @Test
  void 카카오를_해제하면_연결_끊기_작업을_암호화해_등록하고_재인증을_소비한다() throws Exception {
    AppUser user = kakaoUser("8003001");
    Cookie session = kakaoSessionFor(user);
    jdbcTemplate.update(
        "UPDATE app_user SET email = 'agent@example.com', password_hash = ?,"
            + " email_verified_at = now()",
        "$2a$04$abcdefghijklmnopqrstuuABCDEFGHIJKLMNOPQRSTUVWXYZ012345");
    grantStepUp(session);

    unlink("kakao", session).andExpect(status().isNoContent());

    Map<String, Object> event =
        jdbcTemplate.queryForMap(
            "SELECT direction, status, target_key_encrypted, kakao_key_hmac, next_attempt_at,"
                + " user_id FROM legal_kakao_unlink_event");
    assertThat(event.get("direction")).isEqualTo("OUTBOUND_CALL");
    assertThat(event.get("status")).isEqualTo("PENDING");
    assertThat((String) event.get("target_key_encrypted")).isNotBlank().doesNotContain("8003001");
    assertThat(event.get("next_attempt_at")).isNotNull();
    assertThat(event.get("user_id")).isEqualTo(user.getId());
    assertThat(jdbcTemplate.queryForObject("SELECT kakao_provider_key FROM app_user", String.class))
        .isNull();
    assertThat(sessionAttribute(session, StepUpState.STEP_UP_UNTIL_ATTRIBUTE)).isNull();
  }

  @Test
  void 이메일을_해제하면_이메일과_비밀번호를_지운다() throws Exception {
    AppUser user = kakaoUser("8003002");
    Cookie session = kakaoSessionFor(user);
    jdbcTemplate.update(
        "UPDATE app_user SET email = 'agent@example.com', password_hash = 'x',"
            + " email_verified_at = now()");
    grantStepUp(session);

    unlink("email", session).andExpect(status().isNoContent());

    Map<String, Object> row =
        jdbcTemplate.queryForMap("SELECT email, password_hash, email_verified_at FROM app_user");
    assertThat(row.values()).containsOnlyNulls();
  }

  @Test
  void 이메일_로그인수단을_해제하고_다시_연결해도_이전_이메일로_발급된_재설정_링크는_쓸_수_없다() throws Exception {
    AppUser user = kakaoUser("8003003");
    Cookie session = kakaoSessionFor(user);
    jdbcTemplate.update(
        "UPDATE app_user SET email = 'agent@example.com', password_hash = 'x',"
            + " email_verified_at = now() - interval '1 hour'");
    mockMvc
        .perform(jsonPost("/api/auth/password/reset-request", "{\"email\":\"agent@example.com\"}"))
        .andExpect(status().isOk());
    String oldResetToken = flow.lastMailToken("agent@example.com");
    grantStepUp(session);
    unlink("email", session).andExpect(status().isNoContent());
    String ticket = emailTicketFor(session, "link@example.com");
    grantStepUp(session);
    mockMvc
        .perform(jsonPost("/api/me/login-methods/email", linkBody(ticket, PASSWORD), session))
        .andExpect(status().isOk());

    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/auth/password/reset",
                "{\"token\":" + quote(oldResetToken) + ",\"newPassword\":\"Newpass#12\"}")),
        ErrorCode.TOKEN_INVALID);
    assertThat(login("link@example.com", PASSWORD)).isNotNull();
  }

  @Test
  void 마지막_남은_로그인수단은_해제할_수_없다() throws Exception {
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);
    grantStepUp(session);
    assertError(unlink("email", session), ErrorCode.LAST_LOGIN_METHOD);

    AppUser user = kakaoUser("8003003");
    Cookie kakaoSession = kakaoSessionFor(user);
    grantStepUp(kakaoSession);
    assertError(unlink("kakao", kakaoSession), ErrorCode.LAST_LOGIN_METHOD);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM legal_kakao_unlink_event", Integer.class))
        .isZero();
  }

  @Test
  void 해제는_재인증이_없으면_401이다() throws Exception {
    AppUser user = kakaoUser("8003004");
    Cookie session = kakaoSessionFor(user);
    jdbcTemplate.update(
        "UPDATE app_user SET email = 'agent@example.com', password_hash = 'x',"
            + " email_verified_at = now()");

    assertError(unlink("kakao", session), ErrorCode.STEP_UP_REQUIRED);
  }

  @Test
  void 알_수_없는_수단은_400이고_연결되지_않은_수단은_404다() throws Exception {
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);
    grantStepUp(session);

    assertError(unlink("sms", session), ErrorCode.INVALID_REQUEST);
    assertError(unlink("kakao", session), ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 로그인_없이는_401이다() throws Exception {
    assertError(
        mockMvc.perform(AuthFlowSupport.withCsrf(delete("/api/me/login-methods/email"))),
        ErrorCode.UNAUTHENTICATED);
    assertError(
        mockMvc.perform(jsonPost("/api/me/login-methods/email", "{}")), ErrorCode.UNAUTHENTICATED);
  }
}
