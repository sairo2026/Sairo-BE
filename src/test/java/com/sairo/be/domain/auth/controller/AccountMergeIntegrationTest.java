package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.legal.service.DeletionTargetService;
import com.sairo.be.domain.office.dto.request.OfficeRegistrationCreateRequest;
import com.sairo.be.domain.office.entity.OfficeEntityType;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.MembershipInvitationRepository;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.domain.office.service.MembershipInvitationRunner;
import com.sairo.be.domain.office.service.OfficeRegistrationService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AccountLock;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.AuthFlowSupport.KakaoStart;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.AppUserBuilder;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(
    properties = {
      "sairo.auth.account-merge.enabled=true",
      "sairo.office.private-invitations.enabled=true",
      "sairo.office.invitation-dispatch=sync"
    })
class AccountMergeIntegrationTest extends AuthIntegrationTestBase {

  private static final Duration WAIT = Duration.ofSeconds(20);

  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;
  @Autowired private MembershipInvitationRepository invitations;
  @Autowired private MembershipInvitationRunner invitationRunner;
  @Autowired private OfficeRegistrationService registrations;
  @Autowired private DeletionTargetService deletionTargets;
  @Autowired private AccountLock accountLock;
  @Autowired private PlatformTransactionManager transactions;

  enum Trace {
    SECOND_LOGIN_METHOD,
    MARKETING_CONSENT,
    CONSENT_WITHDRAWAL,
    REGISTRATION,
    ENDED_MEMBERSHIP,
    VALID_INVITATION,
    NOTIFICATION,
    INQUIRY
  }

  private AppUser kakaoUser(String key) {
    return appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().kakaoProviderKey(key).build());
  }

  private MockHttpServletRequestBuilder kakaoLink(Cookie session, String code, String agreement)
      throws Exception {
    grantStepUp(session);
    KakaoStart start = flow.startKakao("/api/me/login-methods/kakao/start", session);
    return jsonPost(
        "/api/me/login-methods/kakao",
        "{\"code\":\"" + code + "\",\"state\":\"" + start.state() + "\"" + agreement + "}",
        session);
  }

  private JsonNode mergeOffer(Cookie session, String code) throws Exception {
    return AuthFlowSupport.json(
        assertConsentRequired(
                mockMvc.perform(kakaoLink(session, code, "")), ErrorCode.KAKAO_ALREADY_LINKED)
            .andReturn());
  }

  private String mergeTicket(Cookie session, String code) throws Exception {
    return mergeOffer(session, code).get("mergeTicket").asString();
  }

  private MockHttpServletRequestBuilder merge(Cookie session, String ticket) {
    return jsonPost(
        "/api/me/login-methods/kakao",
        "{\"mergeTicket\":\"" + ticket + "\",\"mergeUnusedAccount\":true}",
        session);
  }

  private MockHttpServletRequestBuilder agreedMerge(Cookie session, String code) throws Exception {
    return merge(session, mergeTicket(session, code));
  }

  private void assertOpen(AppUser user, String kakaoKey) {
    assertThat(account(user))
        .containsEntry("account_status", "ACTIVE")
        .containsEntry("kakao_provider_key", kakaoKey);
  }

  private String ticketFor(Cookie session, String email) throws Exception {
    mockMvc
        .perform(
            jsonPost(
                "/api/me/login-methods/email/verification",
                "{\"email\":\"" + email + "\"}",
                session))
        .andExpect(status().isAccepted());
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPost(
                        "/api/me/login-methods/email/verify",
                        "{\"token\":\"" + flow.lastMailToken(email) + "\"}",
                        session))
                .andExpect(status().isOk())
                .andReturn())
        .get("verifiedEmailTicket")
        .asString();
  }

  private ResultActions linkEmail(Cookie session, String ticket, boolean merge) throws Exception {
    grantStepUp(session);
    return mockMvc.perform(
        jsonPost(
            "/api/me/login-methods/email",
            "{\"verifiedEmailTicket\":\""
                + ticket
                + "\",\"password\":\""
                + PASSWORD
                + "\",\"mergeUnusedAccount\":"
                + merge
                + "}",
            session));
  }

  private ResultActions assertConsentRequired(ResultActions result, ErrorCode conflict)
      throws Exception {
    return assertError(result, conflict)
        .andExpect(jsonPath("$.fieldErrors[0].field").value("mergeUnusedAccount"))
        .andExpect(jsonPath("$.fieldErrors[0].code").value("REQUIRED"));
  }

  private Map<String, Object> account(AppUser user) {
    return jdbcTemplate.queryForMap(
        "SELECT email, kakao_provider_key, account_status, name FROM app_user WHERE id = ?",
        user.getId());
  }

  private void agree(AppUser user, String termsCode, boolean agreed, String path) {
    int inserted =
        jdbcTemplate.update(
            "INSERT INTO terms_agreement (user_id, terms_code, terms_version, agreed, consent_path)"
                + " SELECT ?, terms_code, terms_version, ?, ? FROM terms_catalog WHERE terms_code ="
                + " ? ORDER BY effective_at LIMIT 1",
            user.getId(),
            agreed,
            path,
            termsCode);
    assertThat(inserted).isEqualTo(1);
  }

  private long termsRows(AppUser user) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM terms_agreement WHERE user_id = ?", Long.class, user.getId());
  }

  private TestData.Staff owner() {
    return new TestData(appUserRepository, officeRepository, officeMembershipRepository)
        .approvedStaff(OfficeMembershipRole.OWNER);
  }

  private void pendingInvitation(TestData.Staff owner, String email) {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    invitations.accept(
        owner.office().getId(),
        email,
        OfficeMembershipRole.AGENT,
        true,
        owner.membership().getId(),
        now,
        now.plus(7, ChronoUnit.DAYS));
  }

  private void inquiry(AppUser user) {
    jdbcTemplate.update(
        "INSERT INTO support_inquiry (requester_user_id, category, status, content,"
            + " response_due_at) VALUES (?, 'AUTH', 'OPEN', '내용', now())",
        user.getId());
  }

  private OfficeRegistrationCreateRequest registration() {
    return new OfficeRegistrationCreateRequest(
        OfficeEntityType.INDIVIDUAL,
        "서울특별시 종로구",
        "11110-2020-00001",
        "123-45-67891",
        "사이로공인중개사",
        "홍대표",
        "02-123-4567",
        "서울 종로구 1",
        "REPRESENTATIVE",
        null);
  }

  private void leave(AppUser user, Trace trace) {
    switch (trace) {
      case SECOND_LOGIN_METHOD ->
          jdbcTemplate.update(
              "UPDATE app_user SET kakao_provider_key = '8102999' WHERE id = ?", user.getId());
      case MARKETING_CONSENT -> agree(user, "MARKETING", true, "SIGNUP_EMAIL");
      case CONSENT_WITHDRAWAL -> agree(user, "TOS", false, "ACCOUNT_SETTINGS");
      case REGISTRATION -> registrations.create(user.getId(), registration());
      case ENDED_MEMBERSHIP ->
          jdbcTemplate.update(
              "INSERT INTO office_membership (office_id, user_id, role, status, request_source,"
                  + " cancelled_at) VALUES (?, ?, 'AGENT', 'CANCELLED', 'REQUEST', now())",
              owner().office().getId(),
              user.getId());
      case VALID_INVITATION -> pendingInvitation(owner(), user.getEmail());
      case NOTIFICATION ->
          jdbcTemplate.update(
              "INSERT INTO notification (recipient_user_id, notification_type, message, target_type)"
                  + " VALUES (?, 'OFFICE_REVIEW', '안내', 'NONE')",
              user.getId());
      case INQUIRY -> inquiry(user);
    }
  }

  private <T> Future<T> start(java.util.concurrent.ExecutorService pool, Callable<T> work) {
    return pool.submit(work);
  }

  private void awaitBlockedStatement() {
    await()
        .atMost(WAIT)
        .until(
            () ->
                jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()"
                            + " AND wait_event_type = 'Lock'",
                        Long.class)
                    > 0);
  }

  @Test
  void 필수_약관만_남은_카카오_계정은_동의한_때만_닫고_동의_기록은_그대로_둔다() throws Exception {
    AppUser unused = kakaoUser("8102010");
    agree(unused, "TOS", true, "SIGNUP_KAKAO");
    Cookie unusedSession = kakaoSessionFor(unused);
    AppUser kept = saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);

    MockHttpServletRequestBuilder agreed = agreedMerge(session, "8102010");
    assertOpen(unused, "8102010");

    mockMvc.perform(agreed).andExpect(status().isOk()).andExpect(jsonPath("$.linked").value(true));

    assertThat(account(kept))
        .containsEntry("kakao_provider_key", "8102010")
        .containsEntry("email", "agent@example.com")
        .containsEntry("account_status", "ACTIVE");
    assertThat(account(unused))
        .containsEntry("kakao_provider_key", "deleted-" + unused.getId())
        .containsEntry("account_status", "WITHDRAWN");
    assertThat(termsRows(unused)).isEqualTo(1);
    mockMvc.perform(get("/api/me").cookie(unusedSession)).andExpect(status().isUnauthorized());
    mockMvc.perform(get("/api/me").cookie(session)).andExpect(status().isOk());
  }

  @Test
  void 이메일로_만든_사용하지_않은_계정은_메일_링크로_증명하고_동의해야_합친다() throws Exception {
    AppUser unused = saveEmailUser("taken@example.com", null);
    AppUser kept = kakaoUser("8102013");
    Cookie session = kakaoSessionFor(kept);
    String ticket = ticketFor(session, "taken@example.com");

    assertConsentRequired(linkEmail(session, ticket, false), ErrorCode.EMAIL_ALREADY_REGISTERED);
    linkEmail(session, ticket, true)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.method").value("EMAIL"));

    assertThat(account(kept))
        .containsEntry("email", "taken@example.com")
        .containsEntry("account_status", "ACTIVE");
    assertThat(account(unused)).containsEntry("account_status", "WITHDRAWN");
    assertThat(login("taken@example.com", PASSWORD)).isNotNull();
  }

  @Test
  void 카카오_A로_동의하고_B로_다시_인증하면_B의_계정을_닫지_않는다() throws Exception {
    AppUser agreed = kakaoUser("8102101");
    AppUser other = kakaoUser("8102102");
    AppUser kept = saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);
    assertConsentRequired(
        mockMvc.perform(kakaoLink(session, "8102101", "")), ErrorCode.KAKAO_ALREADY_LINKED);

    ResultActions switched =
        mockMvc.perform(kakaoLink(session, "8102102", ",\"mergeUnusedAccount\":true"));

    assertOpen(other, "8102102");
    assertOpen(agreed, "8102101");
    assertError(switched, ErrorCode.INVALID_REQUEST);
    assertThat(account(kept)).containsEntry("kakao_provider_key", null);
  }

  @Test
  void 동의_요청은_닫을_계정을_가려서_알리고_토큰은_기록에_남기지_않는다(CapturedOutput output) throws Exception {
    AppUser unused = kakaoUser("8102111");
    jdbcTemplate.update(
        "UPDATE app_user SET name = '홍길동', created_at = '2026-12-01T20:00:00Z' WHERE id = ?",
        unused.getId());
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);

    JsonNode offer = mergeOffer(session, "8102111");
    String ticket = offer.get("mergeTicket").asString();

    assertThat(offer.get("mergeAccount").get("maskedName").asString()).isEqualTo("홍*동");
    assertThat(offer.get("mergeAccount").get("joinedOn").asString()).isEqualTo("2026-12-02");
    assertThat(offer.get("mergeAccount").size()).isEqualTo(2);
    assertThat(OffsetDateTime.parse(offer.get("mergeTicketExpiresAt").asString()).toInstant())
        .isBetween(Instant.now().plusSeconds(540), Instant.now().plusSeconds(601));
    assertThat(offer.toString()).doesNotContain("8102111").doesNotContain("홍길동");

    mockMvc.perform(merge(session, ticket)).andExpect(status().isOk());

    assertThat(output.getAll()).doesNotContain(ticket);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ops_audit_log a WHERE position(? IN a::text) > 0",
                Long.class,
                ticket))
        .isZero();
  }

  @Test
  void 합치기_토큰은_다른_세션이나_다른_사용자에게는_통하지_않는다() throws Exception {
    AppUser unused = kakaoUser("8102121");
    AppUser kept = saveEmailUser("agent@example.com", null);
    AppUser stranger = saveEmailUser("other@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);
    String ticket = mergeTicket(session, "8102121");

    for (AppUser user : List.of(kept, stranger)) {
      Cookie another = kakaoSessionFor(user);
      grantStepUp(another);
      assertError(mockMvc.perform(merge(another, ticket)), ErrorCode.TOKEN_INVALID);
    }
    assertOpen(unused, "8102121");

    mockMvc.perform(merge(session, ticket)).andExpect(status().isOk());
  }

  @Test
  void 동의하는_사이_쓰기_시작한_계정은_닫지_않는다() throws Exception {
    AppUser started = kakaoUser("8102131");
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);
    String ticket = mergeTicket(session, "8102131");
    inquiry(started);

    assertError(mockMvc.perform(merge(session, ticket)), ErrorCode.KAKAO_ALREADY_LINKED)
        .andExpect(jsonPath("$.fieldErrors").doesNotExist())
        .andExpect(jsonPath("$.reason").doesNotExist())
        .andExpect(jsonPath("$.mergeTicket").doesNotExist())
        .andExpect(jsonPath("$.mergeAccount").doesNotExist());

    assertOpen(started, "8102131");
  }

  @Test
  void 동의하는_사이_내_계정에_카카오가_연결되고_상대_계정도_쓰기_시작했으면_본인_쪽_사유만_알린다() throws Exception {
    AppUser started = kakaoUser("8102191");
    AppUser kept = saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);
    String ticket = mergeTicket(session, "8102191");
    inquiry(started);
    jdbcTemplate.update(
        "UPDATE app_user SET kakao_provider_key = '8102192' WHERE id = ?", kept.getId());

    assertError(mockMvc.perform(merge(session, ticket)), ErrorCode.KAKAO_ALREADY_LINKED)
        .andExpect(jsonPath("$.reason").value("OWN_KAKAO_LINKED"))
        .andExpect(jsonPath("$.fieldErrors").doesNotExist())
        .andExpect(jsonPath("$.mergeAccount").doesNotExist());

    assertOpen(started, "8102191");
    assertOpen(kept, "8102192");
  }

  @Test
  void 쓰고_있는_카카오_계정은_사유를_알리지_않는다() throws Exception {
    AppUser used = kakaoUser("8102201");
    inquiry(used);
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);

    assertError(mockMvc.perform(kakaoLink(session, "8102201", "")), ErrorCode.KAKAO_ALREADY_LINKED)
        .andExpect(jsonPath("$.reason").doesNotExist())
        .andExpect(jsonPath("$.fieldErrors").doesNotExist())
        .andExpect(jsonPath("$.mergeTicket").doesNotExist())
        .andExpect(jsonPath("$.mergeAccount").doesNotExist());

    assertOpen(used, "8102201");
  }

  @Test
  void 동의하는_사이_카카오가_다른_계정으로_옮겨_가면_어느_계정도_닫지_않는다() throws Exception {
    AppUser before = kakaoUser("8102141");
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);
    String ticket = mergeTicket(session, "8102141");
    jdbcTemplate.update(
        "UPDATE app_user SET kakao_provider_key = '8102142' WHERE id = ?", before.getId());
    AppUser after = kakaoUser("8102141");

    assertError(mockMvc.perform(merge(session, ticket)), ErrorCode.TOKEN_INVALID);

    assertOpen(before, "8102142");
    assertOpen(after, "8102141");
  }

  @Test
  void 합치기를_동시에_두_번_눌러도_한_번만_처리한다() throws Exception {
    AppUser unused = kakaoUser("8102151");
    AppUser kept = saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);
    String ticket = mergeTicket(session, "8102151");
    CyclicBarrier barrier = new CyclicBarrier(2);

    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<Integer> one = start(pool, () -> statusAfter(barrier, merge(session, ticket)));
      Future<Integer> two = start(pool, () -> statusAfter(barrier, merge(session, ticket)));
      assertThat(
              List.of(
                  one.get(WAIT.toSeconds(), TimeUnit.SECONDS),
                  two.get(WAIT.toSeconds(), TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(200, 422);
    }

    assertError(mockMvc.perform(merge(session, ticket)), ErrorCode.TOKEN_INVALID);
    assertOpen(kept, "8102151");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM deletion_queue WHERE target_type = 'MEMBER' AND target_id ="
                    + " ?",
                Long.class,
                unused.getId()))
        .isEqualTo(1);
  }

  @Test
  void 재인증이_끝났으면_토큰을_쓰지_않고_다시_재인증한_뒤_같은_토큰으로_합친다() throws Exception {
    AppUser unused = kakaoUser("8102161");
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);
    String ticket = mergeTicket(session, "8102161");
    assertThat(sessionAttribute(session, StepUpState.STEP_UP_UNTIL_ATTRIBUTE)).isNotNull();
    setSessionAttribute(
        session, StepUpState.STEP_UP_UNTIL_ATTRIBUTE, Instant.now().minusSeconds(1));

    assertError(mockMvc.perform(merge(session, ticket)), ErrorCode.STEP_UP_REQUIRED);
    assertOpen(unused, "8102161");

    grantStepUp(session);
    mockMvc.perform(merge(session, ticket)).andExpect(status().isOk());
    assertThat(sessionAttribute(session, StepUpState.STEP_UP_UNTIL_ATTRIBUTE)).isNull();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"mergeTicket\":\"TICKET\"}",
        "{\"mergeTicket\":\"TICKET\",\"mergeUnusedAccount\":false}",
        "{\"mergeUnusedAccount\":true}",
        "{\"mergeTicket\":\"TICKET\",\"mergeUnusedAccount\":true,\"code\":\"8102171\"}",
        "{\"mergeTicket\":\"TICKET\",\"mergeUnusedAccount\":true,\"state\":\"s\"}",
        "{\"code\":\"8102171\"}",
        "{}"
      })
  void 합치기_요청은_토큰과_동의만_받는다(String body) throws Exception {
    AppUser unused = kakaoUser("8102171");
    saveEmailUser("agent@example.com", null);
    Cookie session = login("agent@example.com", PASSWORD);
    String ticket = mergeTicket(session, "8102171");

    assertError(
        mockMvc.perform(
            jsonPost("/api/me/login-methods/kakao", body.replace("TICKET", ticket), session)),
        ErrorCode.INVALID_REQUEST);

    assertOpen(unused, "8102171");
  }

  @Test
  void 이메일_합치기는_같은_세션에서_알려_준_계정에_동의한_때만_닫는다() throws Exception {
    AppUser first = saveEmailUser("taken@example.com", null);
    AppUser kept = kakaoUser("8102181");
    Cookie session = kakaoSessionFor(kept);
    String ticket = ticketFor(session, "taken@example.com");

    assertConsentRequired(linkEmail(session, ticket, true), ErrorCode.EMAIL_ALREADY_REGISTERED)
        .andExpect(jsonPath("$.mergeAccount.joinedOn").exists())
        .andExpect(jsonPath("$.mergeTicket").doesNotExist());
    assertConsentRequired(
        linkEmail(kakaoSessionFor(kept), ticket, true), ErrorCode.EMAIL_ALREADY_REGISTERED);
    assertThat(account(first)).containsEntry("account_status", "ACTIVE");

    jdbcTemplate.update(
        "UPDATE app_user SET email = 'moved@example.com' WHERE id = ?", first.getId());
    AppUser second = saveEmailUser("taken@example.com", null);
    assertConsentRequired(linkEmail(session, ticket, true), ErrorCode.EMAIL_ALREADY_REGISTERED);
    assertThat(account(first)).containsEntry("account_status", "ACTIVE");
    assertThat(account(second)).containsEntry("account_status", "ACTIVE");

    linkEmail(session, ticket, true).andExpect(status().isOk());
    assertThat(account(first)).containsEntry("account_status", "ACTIVE");
    assertThat(account(second)).containsEntry("account_status", "WITHDRAWN");
  }

  @ParameterizedTest
  @EnumSource(Trace.class)
  void 기록이_하나라도_있는_계정은_동의해도_합치지_않는다(Trace trace) throws Exception {
    AppUser used = saveEmailUser("taken@example.com", null);
    leave(used, trace);
    Cookie session = kakaoSessionFor(kakaoUser("8102020"));

    assertError(
            linkEmail(session, ticketFor(session, "taken@example.com"), true),
            ErrorCode.EMAIL_ALREADY_REGISTERED)
        .andExpect(jsonPath("$.fieldErrors").doesNotExist());

    assertThat(account(used))
        .containsEntry("account_status", "ACTIVE")
        .containsEntry("email", "taken@example.com");
  }

  @Test
  void 두_기기에서_서로_다른_카카오를_동시에_합치면_하나만_되고_다른_카카오_계정은_남는다() throws Exception {
    AppUser first = kakaoUser("8102031");
    AppUser second = kakaoUser("8102032");
    AppUser kept = saveEmailUser("agent@example.com", null);
    MockHttpServletRequestBuilder left = agreedMerge(kakaoSessionFor(kept), "8102031");
    MockHttpServletRequestBuilder right = agreedMerge(kakaoSessionFor(kept), "8102032");
    CyclicBarrier barrier = new CyclicBarrier(2);

    int firstStatus;
    int secondStatus;
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<Integer> one = start(pool, () -> statusAfter(barrier, left));
      Future<Integer> two = start(pool, () -> statusAfter(barrier, right));
      firstStatus = one.get(WAIT.toSeconds(), TimeUnit.SECONDS);
      secondStatus = two.get(WAIT.toSeconds(), TimeUnit.SECONDS);
    }

    assertThat(List.of(firstStatus, secondStatus)).containsExactlyInAnyOrder(200, 409);
    boolean firstWon = firstStatus == 200;
    assertThat(account(kept)).containsEntry("kakao_provider_key", firstWon ? "8102031" : "8102032");
    assertThat(account(firstWon ? first : second)).containsEntry("account_status", "WITHDRAWN");
    assertThat(account(firstWon ? second : first))
        .containsEntry("account_status", "ACTIVE")
        .containsEntry("kakao_provider_key", firstWon ? "8102032" : "8102031");
  }

  private int statusAfter(CyclicBarrier barrier, MockHttpServletRequestBuilder request)
      throws Exception {
    barrier.await();
    return mockMvc.perform(request).andReturn().getResponse().getStatus();
  }

  @Test
  void 신청이_저장되는_중이면_합치기는_기다렸다가_그_기록을_보고_거절한다() throws Exception {
    AppUser other = kakaoUser("8102041");
    AppUser kept = saveEmailUser("agent@example.com", null);
    MockHttpServletRequestBuilder merge = agreedMerge(kakaoSessionFor(kept), "8102041");

    try (var pool = Executors.newSingleThreadExecutor()) {
      Future<Integer> result =
          new TransactionTemplate(transactions)
              .execute(
                  status -> {
                    registrations.create(other.getId(), registration());
                    Future<Integer> pending =
                        start(
                            pool,
                            () -> mockMvc.perform(merge).andReturn().getResponse().getStatus());
                    awaitBlockedStatement();
                    return pending;
                  });
      assertThat(result.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(409);
    }
    assertThat(account(other)).containsEntry("account_status", "ACTIVE");
  }

  @Test
  void 닫힌_계정으로는_사무소_신청을_저장하지_못한다() throws Exception {
    AppUser unused = kakaoUser("8102051");
    saveEmailUser("agent@example.com", null);
    mockMvc
        .perform(agreedMerge(login("agent@example.com", PASSWORD), "8102051"))
        .andExpect(status().isOk());

    assertThatThrownBy(() -> registrations.create(unused.getId(), registration()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.UNAUTHENTICATED));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_registration WHERE applicant_user_id = ?",
                Long.class,
                unused.getId()))
        .isZero();
  }

  @Test
  void 초대를_처리하는_사이_이메일이_옮겨_가면_옮겨_간_계정에만_소속을_만든다() throws Exception {
    AppUser closed = saveEmailUser("taken@example.com", null);
    AppUser kept = kakaoUser("8102061");
    pendingInvitation(owner(), "taken@example.com");

    try (var pool = Executors.newSingleThreadExecutor()) {
      Future<Boolean> processing =
          new TransactionTemplate(transactions)
              .execute(
                  status -> {
                    jdbcTemplate.update(
                        "UPDATE app_user SET email = NULL, password_hash = NULL, email_verified_at"
                            + " = NULL, kakao_provider_key = 'deleted-' || id, account_status ="
                            + " 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
                        closed.getId());
                    jdbcTemplate.update(
                        "UPDATE app_user SET email = 'taken@example.com', password_hash = 'x',"
                            + " email_verified_at = now() WHERE id = ?",
                        kept.getId());
                    Future<Boolean> run =
                        start(
                            pool,
                            () -> {
                              invitationRunner.runDue();
                              return true;
                            });
                    awaitBlockedStatement();
                    return run;
                  });
      processing.get(WAIT.toSeconds(), TimeUnit.SECONDS);
    }
    assertThat(memberships(closed)).isZero();
    assertThat(memberships(kept)).isZero();

    jdbcTemplate.update("UPDATE office_membership_invitation SET next_attempt_at = now()");
    invitationRunner.runDue();

    assertThat(memberships(closed)).isZero();
    assertThat(memberships(kept)).isEqualTo(1);
  }

  private long memberships(AppUser user) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM office_membership WHERE user_id = ?", Long.class, user.getId());
  }

  @Test
  void 닫은_계정을_파기하면_이름과_알림_설정까지_지우고_약관_동의_기록은_남긴다() throws Exception {
    AppUser unused = kakaoUser("8102071");
    agree(unused, "TOS", true, "SIGNUP_KAKAO");
    jdbcTemplate.update(
        "INSERT INTO app_user_notification_preference (user_id, channel_key, enabled) VALUES (?,"
            + " 'VISIT_REMINDER', false)",
        unused.getId());
    saveEmailUser("agent@example.com", null);
    mockMvc
        .perform(agreedMerge(login("agent@example.com", PASSWORD), "8102071"))
        .andExpect(status().isOk());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM deletion_queue WHERE target_type = 'MEMBER' AND target_id ="
                    + " ?",
                Long.class,
                unused.getId()))
        .isEqualTo(1);

    DeletionTargetService.Plan plan = deletionTargets.plan("MEMBER", unused.getId(), Instant.now());
    assertThat(plan.storageTargets()).hasSize(1);
    new TransactionTemplate(transactions)
        .executeWithoutResult(status -> deletionTargets.purge("MEMBER", unused.getId(), plan));

    assertThat(account(unused)).containsEntry("name", "탈퇴한 구성원").containsEntry("email", null);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM app_user_notification_preference WHERE user_id = ?",
                Long.class,
                unused.getId()))
        .isZero();
    assertThat(termsRows(unused)).isEqualTo(1);
    assertThat(deletionTargets.plan("MEMBER", unused.getId(), Instant.now()).storageTargets())
        .isEmpty();
  }

  @Test
  void 계정_잠금은_탈퇴한_계정을_인정하지_않는다() {
    AppUser active = kakaoUser("8102081");
    AppUser withdrawn = kakaoUser("8102082");
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        withdrawn.getId());

    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              assertThat(accountLock.allActive(List.of(active.getId()))).isTrue();
              assertThat(accountLock.allActive(List.of(withdrawn.getId(), active.getId())))
                  .isFalse();
            });
  }
}
