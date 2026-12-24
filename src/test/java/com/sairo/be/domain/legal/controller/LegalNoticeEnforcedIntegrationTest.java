package com.sairo.be.domain.legal.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.legal.entity.LegalNoticeRoute;
import com.sairo.be.domain.legal.service.LegalNoticeCatalog;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.AuthFlowSupport.KakaoStart;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

@IntegrationTest
@TestPropertySource(properties = "sairo.legal-notice.enforced=true")
class LegalNoticeEnforcedIntegrationTest extends LegalNoticeIntegrationTestBase {

  private static final String FIELD = "legalNoticeConfirmation";

  private static String registrationBody() {
    return registrationBody("L-1", "1111111111");
  }

  private static String registrationBody(String license, String business) {
    return "{\"entityType\":\"INDIVIDUAL\",\"registrationAuthority\":\"서울특별시 종로구\","
        + "\"realEstateLicenseNumber\":\""
        + license
        + "\",\"businessRegistrationNumber\":\""
        + business
        + "\","
        + "\"requestedOfficeName\":\"사이로공인중개사\",\"requestedRepresentativeName\":\"홍대표\","
        + "\"requestedRepresentativePhone\":\"02-123-4567\",\"requestedAddress\":\"서울 종로구 1\","
        + "\"applicantRegistrationRelation\":\"REPRESENTATIVE\"}";
  }

  private long officeIdOfConfirmation() {
    return jdbcTemplate.queryForObject(
        "SELECT office_id FROM legal_notice_confirmation", Long.class);
  }

  @Test
  void 이메일_가입은_확인이_없으면_거절하고_계정을_만들지_않으며_있으면_같은_트랜잭션에_기록한다() throws Exception {
    long baseline = appUserRepository.count();
    String emailTicket = flow.sendAndVerifyEmail("agent@example.com");
    String phoneTicket = flow.sendAndVerifyPhone("010-1234-5678");
    String plain = signupBody(emailTicket, phoneTicket, PASSWORD, "홍길동", requiredTerms());

    assertFieldError(mockMvc.perform(jsonPost("/api/auth/signup/email", plain)), FIELD, "REQUIRED");
    assertError(
        mockMvc.perform(
            jsonPost(
                "/api/auth/signup/email",
                withConfirmation(plain, staleConfirmationJson(LegalNoticeRoute.SIGNUP)))),
        ErrorCode.LEGAL_NOTICE_STALE);
    assertThat(appUserRepository.count()).isEqualTo(baseline);
    assertThat(confirmationCount()).isZero();

    mockMvc
        .perform(
            jsonPost(
                "/api/auth/signup/email",
                withConfirmation(plain, confirmationJson(LegalNoticeRoute.SIGNUP))))
        .andExpect(status().isCreated());

    assertThat(appUserRepository.count()).isEqualTo(baseline + 1);
    assertThat(confirmationCount("SIGNUP")).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT office_id IS NULL AND user_id = (SELECT id FROM app_user WHERE email ="
                    + " 'agent@example.com') FROM legal_notice_confirmation",
                Boolean.class))
        .isTrue();
  }

  @Test
  void 카카오_가입도_확인이_없으면_거절하고_있으면_기록한다() throws Exception {
    KakaoStart start = flow.startKakao("/api/auth/kakao/start", null);
    MvcResult login =
        mockMvc
            .perform(
                get("/api/auth/kakao/callback")
                    .cookie(start.cookie())
                    .param("code", "6001001")
                    .param("state", start.state()))
            .andReturn();
    Cookie session = AuthFlowSupport.sessionCookie(login);
    String ticket = flow.sendAndVerifyPhone("010-1234-5678");
    String plain =
        "{\"displayName\":\"홍길동\",\"verifiedPhoneTicket\":\""
            + ticket
            + "\",\"agreedTerms\":"
            + requiredTerms()
            + "}";

    assertFieldError(
        mockMvc.perform(jsonPost("/api/auth/signup/kakao", plain, session)), FIELD, "REQUIRED");
    assertThat(confirmationCount()).isZero();

    mockMvc
        .perform(
            jsonPost(
                "/api/auth/signup/kakao",
                withConfirmation(plain, confirmationJson(LegalNoticeRoute.SIGNUP)),
                session))
        .andExpect(status().isCreated());
    assertThat(confirmationCount("SIGNUP")).isEqualTo(1);
  }

  @Test
  void 사무소_등록_신청은_확인이_없으면_거절하고_있으면_접수와_함께_기록한다() throws Exception {
    AppUser applicant = plainUser();
    Cookie cookie = cookieOf(applicant);

    assertFieldError(
        post("/api/office-registrations", registrationBody(), cookie), FIELD, "REQUIRED");
    assertError(
        post(
            "/api/office-registrations",
            withConfirmation(
                registrationBody(), staleConfirmationJson(LegalNoticeRoute.OFFICE_REGISTER)),
            cookie),
        ErrorCode.LEGAL_NOTICE_STALE);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_registration WHERE applicant_user_id = ?",
                Long.class,
                applicant.getId()))
        .isZero();
    assertThat(confirmationCount()).isZero();

    post(
            "/api/office-registrations",
            withConfirmation(
                registrationBody(), confirmationJson(LegalNoticeRoute.OFFICE_REGISTER)),
            cookie)
        .andExpect(status().isCreated());
    assertThat(confirmationCount("OFFICE_REGISTER")).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT office_id IS NULL AND user_id = ? FROM legal_notice_confirmation",
                Boolean.class,
                applicant.getId()))
        .isTrue();
  }

  @Test
  void 참여_요청은_확인이_없으면_거절하고_있으면_사무소와_묶어_기록한다() throws Exception {
    AppUser applicant = plainUser();
    Cookie cookie = cookieOf(applicant);
    String url = "/api/offices/" + office.getId() + "/memberships";

    assertFieldError(post(url, AGENT_BODY, cookie), FIELD, "REQUIRED");
    assertError(
        post(
            url,
            withConfirmation(AGENT_BODY, staleConfirmationJson(LegalNoticeRoute.STAFF_REQUEST)),
            cookie),
        ErrorCode.LEGAL_NOTICE_STALE);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership WHERE user_id = ?",
                Long.class,
                applicant.getId()))
        .isZero();

    post(
            url,
            withConfirmation(AGENT_BODY, confirmationJson(LegalNoticeRoute.STAFF_REQUEST)),
            cookie)
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("PENDING"));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT qualification_number FROM office_membership WHERE user_id = ?",
                String.class,
                applicant.getId()))
        .isNull();
    assertThat(confirmationCount("STAFF_REQUEST")).isEqualTo(1);
    assertThat(officeIdOfConfirmation()).isEqualTo(office.getId());
  }

  @Test
  void 초대_수락은_확인이_없으면_거절하고_있으면_수락과_함께_기록한다() throws Exception {
    AppUser invitee = plainUser();
    Cookie cookie = cookieOf(invitee);
    long id = invitation(invitee);
    String url = "/api/memberships/" + id + "/accept-invitation";

    assertFieldError(post(url, AGENT_BODY, cookie), FIELD, "REQUIRED");
    assertError(
        post(
            url,
            withConfirmation(AGENT_BODY, staleConfirmationJson(LegalNoticeRoute.INVITE_ACCEPT)),
            cookie),
        ErrorCode.LEGAL_NOTICE_STALE);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT invitation_accepted_at IS NULL FROM office_membership WHERE id = ?",
                Boolean.class,
                id))
        .isTrue();
    assertThat(confirmationCount()).isZero();

    post(
            url,
            withConfirmation(AGENT_BODY, confirmationJson(LegalNoticeRoute.INVITE_ACCEPT)),
            cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.invitationAcceptedAt").exists());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT qualification_number FROM office_membership WHERE id = ?",
                String.class,
                id))
        .isNull();
    assertThat(confirmationCount("INVITE_ACCEPT")).isEqualTo(1);
    assertThat(officeIdOfConfirmation()).isEqualTo(office.getId());
  }

  @Test
  void 직원_승인은_대표가_그_사무소에서_처음_승인할_때만_확인을_요구하고_거절하면_아무것도_바꾸지_않는다() throws Exception {
    long first = pendingRequest(plainUser(), "AGENT");
    String firstUrl = "/api/memberships/" + first + "/approve";
    long approvedBefore =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM office_membership_status_history WHERE to_status = 'APPROVED'",
            Long.class);

    assertFieldError(post(firstUrl, "", ownerCookie), FIELD, "REQUIRED");
    assertFieldError(
        post(firstUrl, "{\"legalStatus\":\"ASSISTANT\"}", ownerCookie), FIELD, "REQUIRED");
    assertError(
        post(
            firstUrl,
            "{\"legalNoticeConfirmation\":"
                + staleConfirmationJson(LegalNoticeRoute.STAFF_APPROVE)
                + "}",
            ownerCookie),
        ErrorCode.LEGAL_NOTICE_STALE);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_membership WHERE id = ?", String.class, first))
        .isEqualTo("PENDING");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership_status_history WHERE to_status ="
                    + " 'APPROVED'",
                Long.class))
        .isEqualTo(approvedBefore);
    assertThat(confirmationCount()).isZero();

    post(
            firstUrl,
            "{\"legalNoticeConfirmation\":"
                + confirmationJson(LegalNoticeRoute.STAFF_APPROVE)
                + "}",
            ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    assertThat(confirmationCount("STAFF_APPROVE")).isEqualTo(1);
    assertThat(officeIdOfConfirmation()).isEqualTo(office.getId());

    long second = pendingRequest(plainUser(), "AGENT");
    post("/api/memberships/" + second + "/approve", "", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    assertThat(confirmationCount("STAFF_APPROVE")).isEqualTo(1);
  }

  @Test
  void 이전_버전의_승인_확인만_있으면_현행_버전_확인이_다시_필요하고_확인하면_다시_확인으로_쌓인다() throws Exception {
    jdbcTemplate.update(
        "INSERT INTO legal_notice_confirmation (route_code, item_code, notice_version,"
            + " content_sha256, user_id, office_id, confirmation_kind) VALUES ('STAFF_APPROVE',"
            + " 'LN_APPROVE_RESPONSIBILITY', '2026-01-01.v0', ?, ?, ?, 'INITIAL')",
        "d".repeat(64),
        owner.user().getId(),
        office.getId());
    long id = pendingRequest(plainUser(), "AGENT");
    String url = "/api/memberships/" + id + "/approve";

    assertFieldError(post(url, "", ownerCookie), FIELD, "REQUIRED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_membership WHERE id = ?", String.class, id))
        .isEqualTo("PENDING");
    assertThat(confirmationCount()).isEqualTo(1);

    post(
            url,
            "{\"legalNoticeConfirmation\":"
                + confirmationJson(LegalNoticeRoute.STAFF_APPROVE)
                + "}",
            ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));

    assertThat(confirmationCount("STAFF_APPROVE")).isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT confirmation_kind FROM legal_notice_confirmation WHERE notice_version ="
                    + " '2026-12-24.v1'",
                String.class))
        .isEqualTo("RECONFIRM");

    long next = pendingRequest(plainUser(), "AGENT");
    post("/api/memberships/" + next + "/approve", "", ownerCookie).andExpect(status().isOk());
  }

  @Test
  void 승인_확인을_단독으로_먼저_보내도_받지_않아_최초_승인의_확인_필수가_우회되지_않는다() throws Exception {
    assertFieldError(
        post(
            "/api/legal-notices/confirmations",
            standaloneJson(LegalNoticeRoute.STAFF_APPROVE),
            ownerCookie),
        "routeCode",
        "NOT_ALLOWED");
    assertThat(confirmationCount()).isZero();

    long id = pendingRequest(plainUser(), "AGENT");
    assertFieldError(
        post("/api/memberships/" + id + "/approve", "", ownerCookie), FIELD, "REQUIRED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_membership WHERE id = ?", String.class, id))
        .isEqualTo("PENDING");
  }

  @Test
  void 가입_등록_참여_수락은_이전_기록이_있어도_매_요청마다_확인이_필요하다() throws Exception {
    AppUser applicant = plainUser();
    jdbcTemplate.update(
        "INSERT INTO legal_notice_confirmation (route_code, item_code, notice_version,"
            + " content_sha256, user_id, office_id, confirmation_kind) VALUES ('STAFF_REQUEST',"
            + " 'LN_STAFF_ACCOUNT_SCOPE', '2026-12-24.v1', ?, ?, ?, 'INITIAL')",
        "e".repeat(64),
        applicant.getId(),
        office.getId());

    assertFieldError(
        post("/api/offices/" + office.getId() + "/memberships", AGENT_BODY, cookieOf(applicant)),
        FIELD,
        "REQUIRED");
  }

  private ResultActions submitEvidence(long registrationId, Cookie cookie) throws Exception {
    return submitEvidence(registrationId, cookie, null, null, null);
  }

  private ResultActions submitEvidence(
      long registrationId, Cookie cookie, String itemCode, String version, String hash)
      throws Exception {
    MockMultipartHttpServletRequestBuilder builder =
        multipart("/api/office-registrations/{id}/evidence", registrationId);
    for (String type :
        List.of("BROKERAGE_LICENSE", "BUSINESS_CERTIFICATE", "REPRESENTATIVE_QUALIFICATION")) {
      builder.param("evidenceType", type);
      builder.file(
          new MockMultipartFile(
              "file", type + ".pdf", "application/pdf", "%PDF-1.4 evidence".getBytes()));
    }
    if (itemCode != null) {
      builder.param("legalNoticeItemCode", itemCode);
    }
    if (version != null) {
      builder.param("legalNoticeVersion", version);
    }
    if (hash != null) {
      builder.param("legalNoticeContentHash", hash);
    }
    builder.cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE));
    builder.header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE);
    builder.cookie(cookie);
    return mockMvc.perform(builder);
  }

  private long insertLegacyDraft(AppUser applicant) {
    return insertLegacyDraft(applicant, "L-1", "1111111111");
  }

  private long insertLegacyDraft(AppUser applicant, String license, String business) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
            + " registration_authority, real_estate_license_number,"
            + " business_registration_number, requested_office_name,"
            + " requested_representative_name, requested_representative_phone,"
            + " requested_address, applicant_registration_relation) VALUES (?, 'DRAFT',"
            + " 'INDIVIDUAL', '서울특별시 종로구', ?, ?, '사이로공인중개사',"
            + " '홍대표', '02-123-4567', '서울 종로구 1', 'REPRESENTATIVE') RETURNING id",
        Long.class,
        applicant.getId(),
        license,
        business);
  }

  private void forceSupplement(long registrationId) {
    jdbcTemplate.update(
        "UPDATE office_registration SET status = 'SUPPLEMENT_REQUESTED', reviewed_at = now(),"
            + " supplement_reason = '서류 보완', supplement_due_at = now() + interval '3 days'"
            + " WHERE id = ?",
        registrationId);
  }

  private String statusOfRegistration(long registrationId) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM office_registration WHERE id = ?", String.class, registrationId);
  }

  @Test
  void 확인_없이_접수된_신청은_보완_요청_뒤_재제출해도_심사로_돌아가지_않는다() throws Exception {
    AppUser applicant = plainUser();
    Cookie cookie = cookieOf(applicant);
    long id = insertLegacyDraft(applicant);
    forceSupplement(id);

    assertFieldError(submitEvidence(id, cookie), FIELD, "REQUIRED");

    assertThat(statusOfRegistration(id)).isEqualTo("SUPPLEMENT_REQUESTED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_registration_revision WHERE registration_id = ?",
                Long.class,
                id))
        .isZero();
    assertThat(confirmationCount()).isZero();
  }

  @Test
  void 확인이_연결된_신청은_보완_요청_뒤_재제출이_성공한다() throws Exception {
    AppUser applicant = plainUser();
    Cookie cookie = cookieOf(applicant);
    post(
            "/api/office-registrations",
            withConfirmation(
                registrationBody(), confirmationJson(LegalNoticeRoute.OFFICE_REGISTER)),
            cookie)
        .andExpect(status().isCreated());
    long id =
        jdbcTemplate.queryForObject(
            "SELECT max(id) FROM office_registration WHERE applicant_user_id = ?",
            Long.class,
            applicant.getId());
    submitEvidence(id, cookie).andExpect(status().isOk());
    forceSupplement(id);

    submitEvidence(id, cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PENDING_REVIEW"));

    assertThat(statusOfRegistration(id)).isEqualTo("PENDING_REVIEW");
  }

  private ResultActions submitWithNotice(long registrationId, Cookie cookie, String hash)
      throws Exception {
    var notice = LegalNoticeCatalog.of(LegalNoticeRoute.OFFICE_REGISTER);
    return submitEvidence(registrationId, cookie, notice.itemCode(), notice.version(), hash);
  }

  private static String currentOfficeRegisterHash() {
    return LegalNoticeCatalog.of(LegalNoticeRoute.OFFICE_REGISTER).contentHash();
  }

  @Test
  void 확인이_연결되지_않은_보완_요청_신청은_증빙과_함께_보낸_확인으로_재제출하고_연결_행이_남는다() throws Exception {
    AppUser applicant = plainUser();
    Cookie cookie = cookieOf(applicant);
    long id = insertLegacyDraft(applicant);
    forceSupplement(id);

    assertFieldError(submitEvidence(id, cookie), FIELD, "REQUIRED");
    assertFieldError(
        submitEvidence(id, cookie, "LN_OFFICE_OWNER_DUTY", "2026-12-24.v1", null),
        "legalNoticeContentHash",
        "REQUIRED");
    assertError(submitWithNotice(id, cookie, "0".repeat(64)), ErrorCode.LEGAL_NOTICE_STALE);
    assertThat(statusOfRegistration(id)).isEqualTo("SUPPLEMENT_REQUESTED");
    assertThat(confirmationCount()).isZero();

    submitWithNotice(id, cookie, currentOfficeRegisterHash())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PENDING_REVIEW"));

    assertThat(statusOfRegistration(id)).isEqualTo("PENDING_REVIEW");
    assertThat(confirmationCount("OFFICE_REGISTER")).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT registration_id FROM legal_notice_confirmation", Long.class))
        .isEqualTo(id);
  }

  @Test
  void 확인_없이_만든_기존_초안도_취소하지_않고_증빙과_함께_보낸_확인으로_제출된다() throws Exception {
    AppUser applicant = plainUser();
    Cookie cookie = cookieOf(applicant);
    long id = insertLegacyDraft(applicant);

    assertError(submitWithNotice(id, cookie, "0".repeat(64)), ErrorCode.LEGAL_NOTICE_STALE);
    assertThat(statusOfRegistration(id)).isEqualTo("DRAFT");

    submitWithNotice(id, cookie, currentOfficeRegisterHash()).andExpect(status().isOk());

    assertThat(statusOfRegistration(id)).isEqualTo("PENDING_REVIEW");
    assertThat(confirmationCount("OFFICE_REGISTER")).isEqualTo(1);
  }

  @Test
  void 이미_연결된_현행_확인이_있으면_증빙과_함께_보낸_확인은_무시하고_새_행을_만들지_않는다() throws Exception {
    AppUser applicant = plainUser();
    Cookie cookie = cookieOf(applicant);
    post(
            "/api/office-registrations",
            withConfirmation(
                registrationBody(), confirmationJson(LegalNoticeRoute.OFFICE_REGISTER)),
            cookie)
        .andExpect(status().isCreated());
    long id =
        jdbcTemplate.queryForObject(
            "SELECT max(id) FROM office_registration WHERE applicant_user_id = ?",
            Long.class,
            applicant.getId());

    submitWithNotice(id, cookie, "0".repeat(64)).andExpect(status().isOk());

    assertThat(confirmationCount("OFFICE_REGISTER")).isEqualTo(1);
  }

  private void linkPreviousVersionConfirmation(AppUser applicant, long registrationId) {
    jdbcTemplate.update(
        "INSERT INTO legal_notice_confirmation (route_code, item_code, notice_version,"
            + " content_sha256, user_id, registration_id, confirmation_kind) VALUES"
            + " ('OFFICE_REGISTER', 'LN_OFFICE_OWNER_DUTY', '2026-01-01.v0', ?, ?, ?,"
            + " 'INITIAL')",
        "f".repeat(64),
        applicant.getId(),
        registrationId);
  }

  private long otherRegistrationWithCurrentConfirmation(
      AppUser applicant, Cookie cookie, String license, String business) throws Exception {
    MvcResult created =
        post(
                "/api/office-registrations",
                withConfirmation(
                    registrationBody(license, business),
                    confirmationJson(LegalNoticeRoute.OFFICE_REGISTER)),
                cookie)
            .andReturn();
    assertThat(created.getResponse().getStatus())
        .as(created.getResponse().getContentAsString())
        .isEqualTo(201);
    long other =
        jdbcTemplate.queryForObject(
            "SELECT max(id) FROM office_registration WHERE applicant_user_id = ?",
            Long.class,
            applicant.getId());
    post("/api/office-registrations/" + other + "/cancel", "", cookie).andExpect(status().isOk());
    return other;
  }

  @Test
  void 이전_버전_확인이_연결된_초안이나_보완_요청_신청도_현행_확인을_같은_신청에_다시_확인으로_쌓는다() throws Exception {
    for (boolean supplement : new boolean[] {false, true}) {
      AppUser applicant = plainUser();
      Cookie cookie = cookieOf(applicant);
      String license = supplement ? "L-2" : "L-1";
      String business = supplement ? "2222222222" : "1111111111";
      long other = otherRegistrationWithCurrentConfirmation(applicant, cookie, license, business);
      long id = insertLegacyDraft(applicant, license, business);
      linkPreviousVersionConfirmation(applicant, id);
      if (supplement) {
        forceSupplement(id);
      }

      assertFieldError(submitEvidence(id, cookie), FIELD, "REQUIRED");
      assertThat(statusOfRegistration(id)).isEqualTo(supplement ? "SUPPLEMENT_REQUESTED" : "DRAFT");

      submitWithNotice(id, cookie, currentOfficeRegisterHash())
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.status").value("PENDING_REVIEW"));

      assertThat(statusOfRegistration(id)).isEqualTo("PENDING_REVIEW");
      assertThat(
              jdbcTemplate.queryForList(
                  "SELECT notice_version || ':' || confirmation_kind FROM legal_notice_confirmation"
                      + " WHERE registration_id = ? ORDER BY id",
                  String.class,
                  id))
          .containsExactly("2026-01-01.v0:INITIAL", "2026-12-24.v1:RECONFIRM");
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT count(*) FROM legal_notice_confirmation WHERE registration_id = ?",
                  Long.class,
                  other))
          .isEqualTo(1L);
    }
  }

  @Test
  void 확인_없이_만든_기존_초안은_증빙을_제출해도_심사로_넘어가지_않고_새로_신청해_확인하면_제출된다() throws Exception {
    AppUser applicant = plainUser();
    Cookie cookie = cookieOf(applicant);
    long legacyDraft = insertLegacyDraft(applicant);

    assertFieldError(submitEvidence(legacyDraft, cookie), FIELD, "REQUIRED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_registration WHERE id = ?", String.class, legacyDraft))
        .isEqualTo("DRAFT");

    post("/api/office-registrations/" + legacyDraft + "/cancel", "", cookie)
        .andExpect(status().isOk());
    post(
            "/api/office-registrations",
            withConfirmation(
                registrationBody(), confirmationJson(LegalNoticeRoute.OFFICE_REGISTER)),
            cookie)
        .andExpect(status().isCreated());
    long fresh =
        jdbcTemplate.queryForObject(
            "SELECT max(id) FROM office_registration WHERE applicant_user_id = ?",
            Long.class,
            applicant.getId());

    submitEvidence(fresh, cookie).andExpect(status().isOk());

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_registration WHERE id = ?", String.class, fresh))
        .isEqualTo("PENDING_REVIEW");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT registration_id FROM legal_notice_confirmation", Long.class))
        .isEqualTo(fresh);
  }

  @Test
  void 단독_확인_기록은_강제_설정과_상관없이_그대로_동작한다() throws Exception {
    post(
            "/api/legal-notices/confirmations",
            standaloneJson(LegalNoticeRoute.EXISTING_USER_NOTICE),
            cookieOf(plainUser()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.confirmationKind").value("INITIAL"));
  }
}
