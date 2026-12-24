package com.sairo.be.domain.legal.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.legal.entity.LegalNoticeRoute;
import com.sairo.be.domain.legal.service.LegalNoticeCatalog;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.AppUserBuilder;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

@IntegrationTest
class LegalNoticeIntegrationTest extends LegalNoticeIntegrationTestBase {

  private static final String CONFIRM_URL = "/api/legal-notices/confirmations";

  @Test
  void 카탈로그는_로그인_없이_조회되고_현행_문구와_해시를_돌려준다() throws Exception {
    mockMvc
        .perform(get("/api/legal-notices/catalog"))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", containsString("max-age=300")))
        .andExpect(jsonPath("$.items.length()").value(6))
        .andExpect(jsonPath("$.items[?(@.routeCode == 'CUSTOMER_NOTICE')]").isEmpty())
        .andExpect(
            jsonPath("$.items[?(@.routeCode == 'STAFF_APPROVE')].itemCode")
                .value("LN_APPROVE_RESPONSIBILITY"))
        .andExpect(jsonPath("$.items[?(@.routeCode == 'SIGNUP')].version").value("2026-12-24.v1"))
        .andExpect(
            jsonPath("$.items[?(@.routeCode == 'SIGNUP')].contentHash")
                .value(LegalNoticeCatalog.of(LegalNoticeRoute.SIGNUP).contentHash()))
        .andExpect(
            jsonPath("$.items[?(@.routeCode == 'EXISTING_USER_NOTICE')].confirmationMethod")
                .value("BUTTON"))
        .andExpect(
            jsonPath("$.items[?(@.routeCode == 'STAFF_REQUEST')].confirmationMethod")
                .value("CHECKBOX"));
  }

  @Test
  void 확인을_기록하면_계정_경로_버전과_해시만_남기고_다시_보내면_기존_기록을_돌려준다() throws Exception {
    AppUser user = plainUser();
    Cookie cookie = cookieOf(user);

    post(CONFIRM_URL, standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE), cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.routeCode").value("EXISTING_USER_NOTICE"))
        .andExpect(jsonPath("$.itemCode").value("LN_ROLE_CHANGE_NOTICE"))
        .andExpect(jsonPath("$.version").value("2026-12-24.v1"))
        .andExpect(jsonPath("$.confirmationKind").value("INITIAL"))
        .andExpect(jsonPath("$.alreadyConfirmed").value(false))
        .andExpect(jsonPath("$.officeId").doesNotExist());
    post(CONFIRM_URL, standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE), cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.confirmationKind").value("INITIAL"))
        .andExpect(jsonPath("$.alreadyConfirmed").value(true));

    assertThat(confirmationCount()).isEqualTo(1);
    Map<String, Object> row = jdbcTemplate.queryForMap("SELECT * FROM legal_notice_confirmation");
    assertThat(row.get("user_id")).isEqualTo(user.getId());
    assertThat(row.get("office_id")).isNull();
    assertThat(row.get("content_sha256"))
        .isEqualTo(LegalNoticeCatalog.of(LegalNoticeRoute.EXISTING_USER_NOTICE).contentHash());
    assertThat(row.get("confirmed_at")).isNotNull();
  }

  @Test
  void 문구_버전이_바뀐_뒤의_확인은_다시_확인으로_쌓인다() throws Exception {
    AppUser user = plainUser();
    Cookie cookie = cookieOf(user);
    jdbcTemplate.update(
        "INSERT INTO legal_notice_confirmation (route_code, item_code, notice_version,"
            + " content_sha256, user_id, confirmation_kind) VALUES ('EXISTING_USER_NOTICE',"
            + " 'LN_ROLE_CHANGE_NOTICE', '2026-01-01.v0', ?, ?, 'INITIAL')",
        "a".repeat(64),
        user.getId());

    mockMvc
        .perform(get("/api/legal-notices/status").cookie(cookie))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.routes[?(@.routeCode == 'EXISTING_USER_NOTICE')].confirmedCurrent")
                .value(false))
        .andExpect(
            jsonPath("$.routes[?(@.routeCode == 'EXISTING_USER_NOTICE')].reconfirmationRequired")
                .value(true))
        .andExpect(
            jsonPath("$.routes[?(@.routeCode == 'EXISTING_USER_NOTICE')].confirmedVersion")
                .value("2026-01-01.v0"));

    post(CONFIRM_URL, standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE), cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.confirmationKind").value("RECONFIRM"))
        .andExpect(jsonPath("$.alreadyConfirmed").value(false));

    assertThat(confirmationCount("EXISTING_USER_NOTICE")).isEqualTo(2);
    mockMvc
        .perform(get("/api/legal-notices/status").cookie(cookie))
        .andExpect(
            jsonPath("$.routes[?(@.routeCode == 'EXISTING_USER_NOTICE')].confirmedCurrent")
                .value(true))
        .andExpect(
            jsonPath("$.routes[?(@.routeCode == 'EXISTING_USER_NOTICE')].reconfirmationRequired")
                .value(false));
  }

  @Test
  void 해시나_버전이_현행과_다르면_409이고_항목_코드가_경로와_다르면_400이며_기록하지_않는다() throws Exception {
    Cookie cookie = cookieOf(plainUser());
    String good = standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE);
    String hash = LegalNoticeCatalog.of(LegalNoticeRoute.EXISTING_USER_NOTICE).contentHash();

    assertError(
        post(CONFIRM_URL, good.replace(hash, "0".repeat(64)), cookie),
        ErrorCode.LEGAL_NOTICE_STALE);
    assertError(
        post(CONFIRM_URL, good.replace(hash, hash.toUpperCase()), cookie),
        ErrorCode.LEGAL_NOTICE_STALE);
    assertError(
        post(CONFIRM_URL, good.replace("2026-12-24.v1", "2026-01-01.v0"), cookie),
        ErrorCode.LEGAL_NOTICE_STALE);
    assertFieldError(
        post(CONFIRM_URL, good.replace("LN_ROLE_CHANGE_NOTICE", "LN_OFFICE_OWNER_DUTY"), cookie),
        "itemCode",
        "INVALID_VALUE");
    assertFieldError(
        post(CONFIRM_URL, good.replace("\"EXISTING_USER_NOTICE\"", "\"CUSTOMER_NOTICE\""), cookie),
        "routeCode",
        "INVALID_VALUE");
    assertError(post(CONFIRM_URL, good, null), ErrorCode.UNAUTHENTICATED);

    assertThat(confirmationCount()).isZero();
  }

  @Test
  void 변경_고지_말고는_단독으로_기록할_수_없고_400이며_변경_고지_대상_판정을_우회하지_못한다() throws Exception {
    AppUser user = plainUser();
    Cookie cookie = cookieOf(user);
    pendingRequest(user, "AGENT");

    for (LegalNoticeRoute route :
        List.of(
            LegalNoticeRoute.SIGNUP,
            LegalNoticeRoute.OFFICE_REGISTER,
            LegalNoticeRoute.STAFF_REQUEST,
            LegalNoticeRoute.INVITE_ACCEPT,
            LegalNoticeRoute.STAFF_APPROVE)) {
      assertFieldError(
          post(CONFIRM_URL, standaloneJson(route), cookie), "routeCode", "NOT_ALLOWED");
    }
    assertFieldError(
        post(CONFIRM_URL, standaloneJson(LegalNoticeRoute.STAFF_APPROVE), ownerCookie),
        "routeCode",
        "NOT_ALLOWED");

    assertThat(confirmationCount()).isZero();
    mockMvc
        .perform(get("/api/legal-notices/status").cookie(cookie))
        .andExpect(jsonPath("$.legalNoticePending").value(true))
        .andExpect(jsonPath("$.routes[?(@.routeCode == 'SIGNUP')].confirmedCurrent").value(false));
    mockMvc
        .perform(get("/api/auth/context").cookie(cookie))
        .andExpect(jsonPath("$.legalNoticePending").value(true));
  }

  @Test
  void 상태_조회는_소속_행이_있는_사무소만_되고_남의_사무소는_404다() throws Exception {
    AppUser stranger = plainUser();
    Cookie strangerCookie = cookieOf(stranger);

    mockMvc
        .perform(get("/api/legal-notices/status?officeId=" + office.getId()).cookie(strangerCookie))
        .andExpect(status().isNotFound());
    mockMvc
        .perform(get("/api/legal-notices/status?officeId=" + office.getId()).cookie(ownerCookie))
        .andExpect(status().isOk());

    pendingRequest(stranger, "AGENT");
    mockMvc
        .perform(get("/api/legal-notices/status?officeId=" + office.getId()).cookie(strangerCookie))
        .andExpect(status().isOk());
  }

  @Test
  void 직원_승인_확인은_승인_요청_본문으로만_기록되고_상태는_기록된_행_기준으로_보인다() throws Exception {
    long id = pendingRequest(plainUser(), "AGENT");

    post(
            "/api/memberships/" + id + "/approve",
            "{\"legalNoticeConfirmation\":"
                + confirmationJson(LegalNoticeRoute.STAFF_APPROVE)
                + "}",
            ownerCookie)
        .andExpect(status().isOk());

    assertThat(confirmationCount("STAFF_APPROVE")).isEqualTo(1);
    mockMvc
        .perform(get("/api/legal-notices/status?officeId=" + office.getId()).cookie(ownerCookie))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.routes[?(@.routeCode == 'STAFF_APPROVE')].confirmedCurrent").value(true));
  }

  @Test
  void 기존_이용자_고지는_계정당_한_번만_대상이고_확인하면_상태와_접근_판정에서_꺼진다() throws Exception {
    AppUser user = plainUser();
    Cookie cookie = cookieOf(user);

    mockMvc
        .perform(get("/api/legal-notices/status").cookie(cookie))
        .andExpect(jsonPath("$.legalNoticePending").value(true));
    mockMvc
        .perform(get("/api/auth/context").cookie(cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.legalNoticePending").value(true));

    post(CONFIRM_URL, standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE), cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.alreadyConfirmed").value(false));

    mockMvc
        .perform(get("/api/legal-notices/status").cookie(cookie))
        .andExpect(jsonPath("$.legalNoticePending").value(false));
    mockMvc
        .perform(get("/api/auth/context").cookie(cookie))
        .andExpect(jsonPath("$.legalNoticePending").value(false));
    post(CONFIRM_URL, standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE), cookie)
        .andExpect(jsonPath("$.alreadyConfirmed").value(true));
    assertThat(confirmationCount("EXISTING_USER_NOTICE")).isEqualTo(1);
  }

  @Test
  void 이전_버전_변경_고지만_확인한_계정은_여전히_대상이고_현행_확인_뒤에_꺼지며_재전송은_멱등이다() throws Exception {
    AppUser user = plainUser();
    Cookie cookie = cookieOf(user);
    jdbcTemplate.update(
        "INSERT INTO legal_notice_confirmation (route_code, item_code, notice_version,"
            + " content_sha256, user_id, confirmation_kind) VALUES ('EXISTING_USER_NOTICE',"
            + " 'LN_ROLE_CHANGE_NOTICE', '2026-01-01.v0', ?, ?, 'INITIAL')",
        "a".repeat(64),
        user.getId());

    mockMvc
        .perform(get("/api/legal-notices/status").cookie(cookie))
        .andExpect(jsonPath("$.legalNoticePending").value(true))
        .andExpect(
            jsonPath("$.routes[?(@.routeCode == 'EXISTING_USER_NOTICE')].reconfirmationRequired")
                .value(true));
    mockMvc
        .perform(get("/api/auth/context").cookie(cookie))
        .andExpect(jsonPath("$.legalNoticePending").value(true));

    post(CONFIRM_URL, standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE), cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.confirmationKind").value("RECONFIRM"))
        .andExpect(jsonPath("$.alreadyConfirmed").value(false));

    mockMvc
        .perform(get("/api/legal-notices/status").cookie(cookie))
        .andExpect(jsonPath("$.legalNoticePending").value(false))
        .andExpect(
            jsonPath("$.routes[?(@.routeCode == 'EXISTING_USER_NOTICE')].reconfirmationRequired")
                .value(false));
    mockMvc
        .perform(get("/api/auth/context").cookie(cookie))
        .andExpect(jsonPath("$.legalNoticePending").value(false));
    post(CONFIRM_URL, standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE), cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.alreadyConfirmed").value(true));
    assertThat(confirmationCount("EXISTING_USER_NOTICE")).isEqualTo(2);
  }

  @Test
  void 가입_확인_기록이_있는_계정과_전화가_없는_계정은_변경_고지_대상이_아니고_단독_확인도_받지_않는다() throws Exception {
    AppUser signedUp = plainUser();
    jdbcTemplate.update(
        "INSERT INTO legal_notice_confirmation (route_code, item_code, notice_version,"
            + " content_sha256, user_id, confirmation_kind) VALUES ('SIGNUP',"
            + " 'LN_SIGNUP_ROLE_SCOPE', '2026-12-24.v1', ?, ?, 'INITIAL')",
        "b".repeat(64),
        signedUp.getId());
    Cookie signedUpCookie = cookieOf(signedUp);
    mockMvc
        .perform(get("/api/legal-notices/status").cookie(signedUpCookie))
        .andExpect(jsonPath("$.legalNoticePending").value(false));
    assertFieldError(
        post(CONFIRM_URL, standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE), signedUpCookie),
        "routeCode",
        "NOT_APPLICABLE");

    AppUser kakaoOnly = appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build());
    Cookie kakaoCookie = cookieOf(kakaoOnly);
    mockMvc
        .perform(get("/api/legal-notices/status").cookie(kakaoCookie))
        .andExpect(jsonPath("$.legalNoticePending").value(false));
    assertFieldError(
        post(CONFIRM_URL, standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE), kakaoCookie),
        "routeCode",
        "NOT_APPLICABLE");

    assertThat(confirmationCount("EXISTING_USER_NOTICE")).isZero();
  }

  @Test
  void 변경_고지_대상_계정은_확인되고_이미_확인한_계정의_재전송은_멱등으로_200이다() throws Exception {
    Cookie cookie = cookieOf(plainUser());

    post(CONFIRM_URL, standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE), cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.alreadyConfirmed").value(false));
    post(CONFIRM_URL, standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE), cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.alreadyConfirmed").value(true));

    assertThat(confirmationCount("EXISTING_USER_NOTICE")).isEqualTo(1);
  }

  @Test
  void 확인_기록은_수정도_삭제도_되지_않는다() throws Exception {
    post(CONFIRM_URL, standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE), cookieOf(plainUser()))
        .andExpect(status().isOk());

    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE legal_notice_confirmation SET notice_version = '2026-01-01.v0'"))
        .isInstanceOf(DataAccessException.class)
        .hasMessageContaining("append-only");
    assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM legal_notice_confirmation"))
        .isInstanceOf(DataAccessException.class)
        .hasMessageContaining("append-only");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT notice_version FROM legal_notice_confirmation", String.class))
        .isEqualTo("2026-12-24.v1");
  }

  @Test
  void 직원_승인은_사무소와_버전당_한_번만_들어가고_참여_요청은_제출할_때마다_쌓이며_경로와_항목이_어긋나면_막힌다() throws Exception {
    AppUser user = plainUser();
    String approve =
        "INSERT INTO legal_notice_confirmation (route_code, item_code, notice_version,"
            + " content_sha256, user_id, office_id, confirmation_kind) VALUES"
            + " ('STAFF_APPROVE', 'LN_APPROVE_RESPONSIBILITY', '2026-12-24.v1', ?, ?, ?,"
            + " 'INITIAL')";
    String request =
        "INSERT INTO legal_notice_confirmation (route_code, item_code, notice_version,"
            + " content_sha256, user_id, office_id, confirmation_kind) VALUES"
            + " ('STAFF_REQUEST', 'LN_STAFF_ACCOUNT_SCOPE', '2026-12-24.v1', ?, ?, ?, 'INITIAL')";
    jdbcTemplate.update(approve, "c".repeat(64), user.getId(), office.getId());
    jdbcTemplate.update(request, "c".repeat(64), user.getId(), office.getId());

    assertThatThrownBy(
            () -> jdbcTemplate.update(approve, "c".repeat(64), user.getId(), office.getId()))
        .isInstanceOf(DataAccessException.class);
    jdbcTemplate.update(request, "c".repeat(64), user.getId(), office.getId());
    assertThat(confirmationCount("STAFF_REQUEST")).isEqualTo(2);
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "INSERT INTO legal_notice_confirmation (route_code, item_code, notice_version,"
                        + " content_sha256, user_id, confirmation_kind) VALUES ('SIGNUP',"
                        + " 'LN_STAFF_ACCOUNT_SCOPE', '2026-12-24.v1', ?, ?, 'INITIAL')",
                    "c".repeat(64),
                    user.getId()))
        .isInstanceOf(DataAccessException.class);
  }

  @Test
  void 참여_요청은_취소_뒤_다시_제출해도_확인이_새_행으로_쌓이고_다시_확인으로_표시된다() throws Exception {
    AppUser user = plainUser();
    Cookie cookie = cookieOf(user);
    String url = "/api/offices/" + office.getId() + "/memberships";
    String body = withConfirmation(AGENT_BODY, confirmationJson(LegalNoticeRoute.STAFF_REQUEST));

    for (int attempt = 0; attempt < 2; attempt++) {
      post(url, body, cookie).andExpect(status().isCreated());
      long id =
          jdbcTemplate.queryForObject(
              "SELECT max(id) FROM office_membership WHERE user_id = ?", Long.class, user.getId());
      post("/api/memberships/" + id + "/cancel", "", cookie).andExpect(status().isOk());
    }

    assertThat(confirmationCount("STAFF_REQUEST")).isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT confirmation_kind FROM legal_notice_confirmation ORDER BY id",
                String.class))
        .containsExactly("INITIAL", "RECONFIRM");
  }

  @Test
  void 사무소_등록_신청은_취소_뒤_새로_신청해도_신청마다_확인_행이_쌓인다() throws Exception {
    AppUser user = plainUser();
    Cookie cookie = cookieOf(user);
    String body =
        withConfirmation(
            "{\"entityType\":\"INDIVIDUAL\",\"registrationAuthority\":\"서울특별시 종로구\","
                + "\"realEstateLicenseNumber\":\"L-1\",\"businessRegistrationNumber\":\"1111111111\","
                + "\"requestedOfficeName\":\"사이로공인중개사\",\"requestedRepresentativeName\":\"홍대표\","
                + "\"requestedRepresentativePhone\":\"02-123-4567\",\"requestedAddress\":\"서울 종로구 1\","
                + "\"applicantRegistrationRelation\":\"REPRESENTATIVE\"}",
            confirmationJson(LegalNoticeRoute.OFFICE_REGISTER));

    for (int attempt = 0; attempt < 2; attempt++) {
      post("/api/office-registrations", body, cookie).andExpect(status().isCreated());
      long id =
          jdbcTemplate.queryForObject(
              "SELECT max(id) FROM office_registration WHERE applicant_user_id = ?",
              Long.class,
              user.getId());
      post("/api/office-registrations/" + id + "/cancel", "", cookie).andExpect(status().isOk());
    }

    assertThat(confirmationCount("OFFICE_REGISTER")).isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(DISTINCT registration_id) FROM legal_notice_confirmation",
                Long.class))
        .isEqualTo(2L);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT confirmation_kind FROM legal_notice_confirmation ORDER BY id",
                String.class))
        .containsExactly("INITIAL", "RECONFIRM");
  }

  @Test
  void 강제_설정이_꺼져_있으면_확인_필드가_없는_요청은_기존처럼_처리하고_기록하지_않는다() throws Exception {
    long id = pendingRequest(plainUser(), "AGENT");

    post("/api/memberships/" + id + "/approve", "", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    post("/api/offices/" + office.getId() + "/memberships", AGENT_BODY, cookieOf(plainUser()))
        .andExpect(status().isCreated());

    assertThat(confirmationCount()).isZero();
  }

  @Test
  void 강제_설정이_꺼져_있으면_가입_등록_참여_수락_승인_다섯_경로가_필드_없이_기존처럼_성공한다() throws Exception {
    String emailTicket = flow.sendAndVerifyEmail("plain@example.com");
    String phoneTicket = flow.sendAndVerifyPhone("010-1234-5678");
    mockMvc
        .perform(
            jsonPost(
                "/api/auth/signup/email",
                signupBody(emailTicket, phoneTicket, PASSWORD, "홍길동", requiredTerms())))
        .andExpect(status().isCreated());

    String registration =
        "{\"entityType\":\"INDIVIDUAL\",\"registrationAuthority\":\"서울특별시 종로구\","
            + "\"realEstateLicenseNumber\":\"L-1\",\"businessRegistrationNumber\":\"1111111111\","
            + "\"requestedOfficeName\":\"사이로공인중개사\",\"requestedRepresentativeName\":\"홍대표\","
            + "\"requestedRepresentativePhone\":\"02-123-4567\",\"requestedAddress\":\"서울 종로구 1\","
            + "\"applicantRegistrationRelation\":\"REPRESENTATIVE\"}";
    post("/api/office-registrations", registration, cookieOf(plainUser()))
        .andExpect(status().isCreated());

    post("/api/offices/" + office.getId() + "/memberships", AGENT_BODY, cookieOf(plainUser()))
        .andExpect(status().isCreated());

    AppUser invitee = plainUser();
    long invitationId = invitation(invitee);
    post("/api/memberships/" + invitationId + "/accept-invitation", AGENT_BODY, cookieOf(invitee))
        .andExpect(status().isOk());

    long requestId = pendingRequest(plainUser(), "AGENT");
    post("/api/memberships/" + requestId + "/approve", "", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));

    assertThat(confirmationCount()).isZero();
  }

  @Test
  void 강제_설정이_꺼져_있어도_필드를_보내면_검증하고_맞으면_같은_트랜잭션에서_기록한다() throws Exception {
    AppUser applicant = plainUser();
    Cookie applicantCookie = cookieOf(applicant);
    String url = "/api/offices/" + office.getId() + "/memberships";
    String stale =
        withConfirmation(AGENT_BODY, staleConfirmationJson(LegalNoticeRoute.STAFF_REQUEST));

    assertError(post(url, stale, applicantCookie), ErrorCode.LEGAL_NOTICE_STALE);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership WHERE user_id = ?",
                Long.class,
                applicant.getId()))
        .isZero();
    assertThat(confirmationCount()).isZero();

    post(
            url,
            withConfirmation(AGENT_BODY, confirmationJson(LegalNoticeRoute.STAFF_REQUEST)),
            applicantCookie)
        .andExpect(status().isCreated());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT qualification_number FROM office_membership WHERE user_id = ?",
                String.class,
                applicant.getId()))
        .isEqualTo("서울-2020-0001");
    assertThat(confirmationCount("STAFF_REQUEST")).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT office_id FROM legal_notice_confirmation", Long.class))
        .isEqualTo(office.getId());
  }

  @Test
  void 직원_승인_본문의_확인은_기존_법적_신분_입력과_함께_쓸_수_있다() throws Exception {
    long id = pendingRequest(plainUser(), "AGENT");
    String body =
        "{\"legalStatus\":\"ASSISTANT\",\"legalNoticeConfirmation\":"
            + confirmationJson(LegalNoticeRoute.STAFF_APPROVE)
            + "}";

    post("/api/memberships/" + id + "/approve", body, ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    assertThat(confirmationCount("STAFF_APPROVE")).isEqualTo(1);
  }

  @Test
  void 가입_요청_본문에_확인_필드를_보내면_가입과_함께_기록한다() throws Exception {
    String emailTicket = flow.sendAndVerifyEmail("signup@example.com");
    String phoneTicket = flow.sendAndVerifyPhone("010-1234-5678");
    String body =
        withConfirmation(
            signupBody(emailTicket, phoneTicket, PASSWORD, "홍길동", requiredTerms()),
            confirmationJson(LegalNoticeRoute.SIGNUP));

    mockMvc.perform(jsonPost("/api/auth/signup/email", body)).andExpect(status().isCreated());

    assertThat(confirmationCount("SIGNUP")).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT user_id = (SELECT id FROM app_user WHERE email = 'signup@example.com')"
                    + " FROM legal_notice_confirmation",
                Boolean.class))
        .isTrue();
  }
}
