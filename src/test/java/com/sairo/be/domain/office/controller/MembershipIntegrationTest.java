package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPatch;
import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.AuthFlowSupport.withCsrf;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.domain.office.service.MembershipExpiryService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.AppUserBuilder;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class MembershipIntegrationTest extends AuthIntegrationTestBase {

  private static final String AGENT_BODY =
      "{\"role\":\"AGENT\",\"qualificationNumber\":\"서울-2020-0001\","
          + "\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}";
  private static final String DEPUTY_BODY =
      "{\"role\":\"DEPUTY\",\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}";

  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;
  @Autowired private MembershipExpiryService expiryService;
  @Autowired private PlatformTransactionManager transactionManager;

  @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
  private com.sairo.be.global.port.stub.StubMailSender stubMail;

  private TestData.Staff owner;
  private Cookie ownerCookie;
  private Office office;

  @BeforeEach
  void setUp() {
    owner = data().approvedStaff(OfficeMembershipRole.OWNER);
    office = owner.office();
    ownerCookie = cookieOf(owner);
    registerOffice(owner);
  }

  private void registerOffice(TestData.Staff officeOwner) {
    jdbcTemplate.update(
        "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " requested_office_name, requested_representative_name,"
            + " requested_representative_phone, requested_address, applicant_registration_relation,"
            + " resulting_office_id, reviewed_at) SELECT ?, 'APPROVED', entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " name, representative_name, representative_phone, address, '대표', id, now()"
            + " FROM office WHERE id = ?",
        officeOwner.user().getId(),
        officeOwner.office().getId());
  }

  private TestData data() {
    return new TestData(appUserRepository, officeRepository, officeMembershipRepository);
  }

  private Cookie cookieOf(TestData.Staff staff) {
    return sessions.cookie(
        sessions.createMemberSession(staff.principal(), Instant.now(), Instant.now()));
  }

  private TestData.Staff staffIn(OfficeMembershipRole role) {
    return data()
        .approvedStaffIn(
            office, appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build()), role);
  }

  private int userSequence;

  private AppUser plainUser() {
    userSequence++;
    return saveEmailUser(
        "member" + userSequence + "@example.com", String.format("010-7000-%04d", userSequence));
  }

  private Cookie plainCookie(AppUser user) {
    return sessions.cookie(
        sessions.createMemberSession(
            new com.sairo.be.global.security.StaffPrincipal(
                user.getId(), null, null, user.getName(), null),
            Instant.now(),
            Instant.now()));
  }

  private ResultActions post(String url, String body, Cookie cookie) throws Exception {
    return mockMvc.perform(cookie == null ? jsonPost(url, body) : jsonPost(url, body, cookie));
  }

  private ResultActions post(String url, String body) throws Exception {
    return post(url, body, null);
  }

  private long pendingRequest(AppUser user, String role) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO office_membership (office_id, user_id, role, status, request_source,"
            + " qualification_number, employment_report_confirmed, training_confirmed) VALUES"
            + " (?, ?, ?, 'PENDING', 'REQUEST', ?, true, true) RETURNING id",
        Long.class,
        office.getId(),
        user.getId(),
        role,
        role.equals("AGENT") ? "서울-1" : null);
  }

  private long invitation(AppUser user, boolean accepted, int hoursUntilExpiry) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO office_membership (office_id, user_id, role, status, request_source,"
            + " invitation_expires_at, invitation_accepted_at) VALUES (?, ?, 'AGENT', 'PENDING',"
            + " 'INVITE', now() + (? || ' hours')::interval, "
            + (accepted ? "now()" : "NULL")
            + ") RETURNING id",
        Long.class,
        office.getId(),
        user.getId(),
        String.valueOf(hoursUntilExpiry));
  }

  private String statusOf(long id) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM office_membership WHERE id = ?", String.class, id);
  }

  private long versionOf(long id) {
    return jdbcTemplate.queryForObject(
        "SELECT version FROM office_membership WHERE id = ?", Long.class, id);
  }

  private MockHttpServletRequestBuilder deleteWithBody(String url, String body, Cookie cookie) {
    return withCsrf(
        delete(url)
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
            .content(body)
            .cookie(cookie));
  }

  @Test
  void 검색은_인증_완료_사무소만_사업자번호나_이름과_지역으로_찾고_민감값은_주지_않는다() throws Exception {
    var unverified =
        officeRepository.saveAndFlush(
            com.sairo.be.support.fixture.OfficeBuilder.anOffice().name("미인증공인중개사").build());
    Cookie cookie = plainCookie(plainUser());
    String body =
        mockMvc
            .perform(
                get("/api/offices/search?businessRegistrationNumber="
                        + office.getBusinessRegistrationNumber())
                    .cookie(cookie))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalElements").value(1))
            .andExpect(jsonPath("$.items[0].officeId").value(office.getId()))
            .andExpect(jsonPath("$.items[0].name").value(office.getName()))
            .andExpect(jsonPath("$.items[0].regionLabel").value("서울특별시 종로구"))
            .andExpect(
                jsonPath("$.items[0].registrationAuthority")
                    .value(office.getRegistrationAuthority()))
            .andExpect(
                jsonPath("$.items[0].licenseNumberMasked")
                    .value(org.hamcrest.Matchers.matchesPattern("\\*{5}-\\*{4}-\\*\\d{4}")))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(body)
        .doesNotContain(office.getBusinessRegistrationNumber())
        .doesNotContain(office.getRealEstateLicenseNumber())
        .doesNotContain(office.getRepresentativeName())
        .doesNotContain(office.getAddress())
        .doesNotContain("realEstateLicenseNumber")
        .doesNotContain("\"address\"")
        .doesNotContain("representativePhone")
        .doesNotContain("businessRegistrationNumber");
    mockMvc
        .perform(get("/api/offices/search?name=공인중개사&region=종로").cookie(cookie))
        .andExpect(jsonPath("$.totalElements").value(1));
    mockMvc
        .perform(
            get("/api/offices/search?licenseNumber=" + office.getRealEstateLicenseNumber())
                .cookie(cookie))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(office.getId()));
    mockMvc
        .perform(
            get("/api/offices/search?businessRegistrationNumber="
                    + unverified.getBusinessRegistrationNumber())
                .cookie(cookie))
        .andExpect(jsonPath("$.totalElements").value(0))
        .andExpect(jsonPath("$.items.length()").value(0));
  }

  @Test
  void 종료한_사무소는_검색과_참여_요청에서_빠진다() throws Exception {
    Cookie cookie = plainCookie(plainUser());
    jdbcTemplate.update("UPDATE office SET closed_at = now() WHERE id = ?", office.getId());
    mockMvc
        .perform(
            get("/api/offices/search?businessRegistrationNumber="
                    + office.getBusinessRegistrationNumber())
                .cookie(cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));
    assertError(
        post("/api/offices/" + office.getId() + "/memberships", AGENT_BODY, cookie),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 검색은_조건이_부족하면_400이고_로그인이_없으면_401이다() throws Exception {
    Cookie cookie = plainCookie(plainUser());
    assertError(
        mockMvc.perform(get("/api/offices/search?name=가").cookie(cookie)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(get("/api/offices/search").cookie(cookie)), ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(get("/api/offices/search?name=가&region=나&size=3").cookie(cookie)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(get("/api/offices/search?name=가&region=나")), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 참여_요청은_사용자당_10분에_30회까지이고_사무소_존재와_무관하게_31번째는_429다() throws Exception {
    Cookie cookie = plainCookie(plainUser());
    for (int i = 0; i < 30; i++) {
      assertError(
          post("/api/offices/999999/memberships", AGENT_BODY, cookie),
          ErrorCode.RESOURCE_NOT_FOUND);
    }

    assertError(
        post("/api/offices/999999/memberships", AGENT_BODY, cookie), ErrorCode.RATE_LIMITED);
    assertError(
        post("/api/offices/" + office.getId() + "/memberships", AGENT_BODY, cookie),
        ErrorCode.RATE_LIMITED);
  }

  @Test
  void 참여_요청은_대기_소속을_만들고_본인_상태에_보인다() throws Exception {
    AppUser user = plainUser();
    Cookie cookie = plainCookie(user);
    post("/api/offices/" + office.getId() + "/memberships", AGENT_BODY, cookie)
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("PENDING"))
        .andExpect(jsonPath("$.role").value("AGENT"))
        .andExpect(jsonPath("$.officeId").value(office.getId()))
        .andExpect(jsonPath("$.version").value(1));
    mockMvc
        .perform(get("/api/memberships/me").cookie(cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.officeName").value(office.getName()))
        .andExpect(jsonPath("$.requestSource").value("REQUEST"))
        .andExpect(jsonPath("$.expiresAt").exists())
        .andExpect(jsonPath("$.resolved").doesNotExist());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership_status_history WHERE to_status = 'PENDING'"
                    + " AND changed_by_type = 'APPLICANT'",
                Long.class))
        .isEqualTo(1L);
  }

  @Test
  void 참여_요청은_명시한_역할별_입력이_틀리면_400이고_없거나_미인증_사무소는_404다() throws Exception {
    Cookie cookie = plainCookie(plainUser());
    String url = "/api/offices/" + office.getId() + "/memberships";
    assertError(
        post(
            url,
            "{\"role\":\"OWNER\",\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}",
            cookie),
        ErrorCode.INVALID_REQUEST);
    assertError(
        post(
            url,
            "{\"role\":\"AGENT\",\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}",
            cookie),
        ErrorCode.INVALID_REQUEST);
    assertError(
        post(
            url,
            "{\"role\":\"DEPUTY\",\"qualificationNumber\":\"1\",\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}",
            cookie),
        ErrorCode.INVALID_REQUEST);
    assertError(
        post(
            url,
            "{\"role\":\"AGENT\",\"qualificationNumber\":\"1\",\"employmentReportConfirmed\":false,\"trainingConfirmed\":true}",
            cookie),
        ErrorCode.INVALID_REQUEST);
    assertError(post(url, "{\"role\":\"MANAGER\"}", cookie), ErrorCode.INVALID_REQUEST);
    assertError(
        post("/api/offices/99999/memberships", AGENT_BODY, cookie), ErrorCode.RESOURCE_NOT_FOUND);
    var unverified =
        officeRepository.saveAndFlush(
            com.sairo.be.support.fixture.OfficeBuilder.anOffice().build());
    assertError(
        post("/api/offices/" + unverified.getId() + "/memberships", AGENT_BODY, cookie),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(post(url, AGENT_BODY, null), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 참여_요청은_이미_진행_중이거나_승인된_소속이_있으면_409다() throws Exception {
    Cookie cookie = plainCookie(plainUser());
    String url = "/api/offices/" + office.getId() + "/memberships";
    post(url, DEPUTY_BODY, cookie).andExpect(status().isCreated());
    assertError(post(url, DEPUTY_BODY, cookie), ErrorCode.PENDING_MEMBERSHIP_EXISTS);
    assertError(
        post(url, AGENT_BODY, cookieOf(staffIn(OfficeMembershipRole.AGENT))),
        ErrorCode.PENDING_MEMBERSHIP_EXISTS);
  }

  @Test
  void 본인_상태_조회는_없으면_404이고_로그인이_없으면_401이다() throws Exception {
    assertError(
        mockMvc.perform(get("/api/memberships/me").cookie(plainCookie(plainUser()))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(get("/api/memberships/me")), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 취소는_대기_요청을_취소하고_이력을_남기며_남의_요청은_404_종료된_요청은_409다() throws Exception {
    AppUser user = plainUser();
    Cookie cookie = plainCookie(user);
    long id = pendingRequest(user, "AGENT");
    String url = "/api/memberships/" + id + "/cancel";
    assertError(post(url, "", plainCookie(plainUser())), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(post(url, ""), ErrorCode.UNAUTHENTICATED);
    post(url, "", cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"));
    assertError(post(url, "", cookie), ErrorCode.INVALID_TRANSITION);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership_status_history WHERE to_status ="
                    + " 'CANCELLED'",
                Long.class))
        .isEqualTo(1L);
  }

  @Test
  void 승인은_대기_요청을_승인하고_신청자_세션에_바로_반영한다() throws Exception {
    AppUser user = plainUser();
    Cookie applicant = plainCookie(user);
    long id = pendingRequest(user, "AGENT");
    mockMvc
        .perform(get("/api/offices/current").cookie(applicant))
        .andExpect(status().isForbidden());
    post("/api/memberships/" + id + "/approve", "", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"))
        .andExpect(jsonPath("$.version").value(2));
    mockMvc.perform(get("/api/offices/current").cookie(applicant)).andExpect(status().isOk());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership_status_history WHERE to_status ="
                    + " 'APPROVED' AND changed_by_type = 'OWNER' AND changed_by_membership_id = ?",
                Long.class,
                owner.membership().getId()))
        .isEqualTo(1L);
  }

  @Test
  void 참여_신청_뒤_내부_시험으로_분류된_사무소의_일반_신청은_승인할_수_없다() throws Exception {
    long id = pendingRequest(plainUser(), "AGENT");
    jdbcTemplate.update(
        "INSERT INTO billing_internal_test_office_event (office_id, action, operator_id, reason)"
            + " VALUES (?, 'CLASSIFY', ?, '시험')",
        office.getId(),
        new BillingFixtures(jdbcTemplate).creatorOperator());
    for (String body : new String[] {"", "{\"legalStatus\":\"UNCONFIRMED\"}"}) {
      assertError(
          post("/api/memberships/" + id + "/approve", body, ownerCookie), ErrorCode.FORBIDDEN);
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_membership WHERE id = ?", String.class, id))
        .isEqualTo("PENDING");
  }

  @Test
  void 초대_뒤_내부_시험으로_분류된_사무소의_초대는_다시_보내거나_수락할_수_없다() throws Exception {
    AppUser invitee = plainUser();
    long id = invitation(invitee, false, 24);
    jdbcTemplate.update(
        "INSERT INTO billing_internal_test_office_event (office_id, action, operator_id, reason)"
            + " VALUES (?, 'CLASSIFY', ?, '시험')",
        office.getId(),
        new BillingFixtures(jdbcTemplate).creatorOperator());

    assertError(
        post("/api/memberships/" + id + "/invitation/resend", "", ownerCookie),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        post("/api/memberships/" + id + "/accept-invitation", AGENT_BODY, plainCookie(invitee)),
        ErrorCode.RESOURCE_NOT_FOUND);
    org.mockito.Mockito.verify(stubMail, org.mockito.Mockito.never())
        .send(org.mockito.ArgumentMatchers.any());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT invitation_accepted_at IS NULL AND status = 'PENDING' FROM"
                    + " office_membership WHERE id = ?",
                Boolean.class,
                id))
        .isTrue();
    assertThat(versionOf(id)).isEqualTo(1L);
  }

  @Test
  void 시험_분류가_커밋되는_동안_들어온_일반_신청_승인은_기다린_뒤_거절한다() throws Exception {
    long id = pendingRequest(plainUser(), "AGENT");
    long operator = new BillingFixtures(jdbcTemplate).creatorOperator();
    var pool = Executors.newSingleThreadExecutor();
    try {
      var approval =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    jdbcTemplate.update(
                        "INSERT INTO billing_internal_test_office_event (office_id, action,"
                            + " operator_id, reason) VALUES (?, 'CLASSIFY', ?, '시험')",
                        office.getId(),
                        operator);
                    var submitted =
                        pool.submit(
                            () ->
                                post("/api/memberships/" + id + "/approve", "", ownerCookie)
                                    .andReturn()
                                    .getResponse()
                                    .getStatus());
                    boolean waiting = false;
                    for (int i = 0; i < 100 && !waiting && !submitted.isDone(); i++) {
                      jdbcTemplate.queryForList("SELECT pg_sleep(0.1)::text", String.class);
                      waiting =
                          Boolean.TRUE.equals(
                              jdbcTemplate.queryForObject(
                                  "SELECT EXISTS (SELECT FROM pg_locks WHERE locktype = 'advisory'"
                                      + " AND NOT granted AND pg_backend_pid() = ANY"
                                      + " (pg_blocking_pids(pid)))",
                                  Boolean.class));
                    }
                    assertThat(waiting).isTrue();
                    assertThat(submitted.isDone()).isFalse();
                    return submitted;
                  });
      assertThat(approval.get(60, TimeUnit.SECONDS)).isEqualTo(403);
    } finally {
      pool.shutdownNow();
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_membership WHERE id = ?", String.class, id))
        .isEqualTo("PENDING");
  }

  @Test
  void 결제_전_사무소에서도_대표는_참여_요청을_승인하고_거절할_수_있다() throws Exception {
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status, pre_payment_since) VALUES (?, 'SOLO',"
            + " 'PRE_PAYMENT', now())",
        office.getId());
    AppUser approved = plainUser();
    long approvedId = pendingRequest(approved, "DEPUTY");
    post("/api/memberships/" + approvedId + "/approve", "", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    long rejectedId = pendingRequest(plainUser(), "DEPUTY");
    post("/api/memberships/" + rejectedId + "/reject", "{\"reason\":\"시험 거절\"}", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("REJECTED"));
  }

  @Test
  void 승인은_중개보조원_5배_한도를_넘으면_409이고_명부의_AGENT가_있으면_통과한다() throws Exception {
    for (int i = 0; i < 5; i++) {
      staffIn(OfficeMembershipRole.DEPUTY);
    }
    long id = pendingRequest(plainUser(), "DEPUTY");
    assertError(
        post("/api/memberships/" + id + "/approve", "", ownerCookie),
        ErrorCode.DEPUTY_QUOTA_EXCEEDED);
    jdbcTemplate.update(
        "INSERT INTO employment_roster (office_id, person_name, legal_qualification,"
            + " employment_start_date, confirmation_source) VALUES (?, '김중개', 'AGENT',"
            + " current_date, 'MANUAL_ENTRY')",
        office.getId());
    post("/api/memberships/" + id + "/approve", "", ownerCookie).andExpect(status().isOk());
  }

  @Test
  void 승인과_거절은_초대_미수락_만료_종료_요청이면_409이고_남의_사무소나_없으면_404다() throws Exception {
    long unaccepted = invitation(plainUser(), false, 48);
    long expired = invitation(plainUser(), true, -1);
    long done = pendingRequest(plainUser(), "AGENT");
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'CANCELLED', cancelled_at = now(), resolved_at ="
            + " now() WHERE id = ?",
        done);
    for (long id : new long[] {unaccepted, expired, done}) {
      assertError(
          post("/api/memberships/" + id + "/approve", "", ownerCookie),
          ErrorCode.INVALID_TRANSITION);
      assertError(
          post("/api/memberships/" + id + "/reject", "{\"reason\":\"사유\"}", ownerCookie),
          ErrorCode.INVALID_TRANSITION);
    }
    assertError(
        post("/api/memberships/99999/approve", "", ownerCookie), ErrorCode.RESOURCE_NOT_FOUND);
    var other = data().approvedStaff(OfficeMembershipRole.OWNER);
    long foreign = pendingRequest(plainUser(), "AGENT");
    assertError(
        post("/api/memberships/" + foreign + "/approve", "", cookieOf(other)),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 승인과_거절은_대표만_하고_거절은_사유가_필요하다() throws Exception {
    long id = pendingRequest(plainUser(), "AGENT");
    Cookie agent = cookieOf(staffIn(OfficeMembershipRole.AGENT));
    assertError(post("/api/memberships/" + id + "/approve", "", agent), ErrorCode.FORBIDDEN);
    assertError(
        post("/api/memberships/" + id + "/reject", "{\"reason\":\"x\"}", agent),
        ErrorCode.FORBIDDEN);
    assertError(post("/api/memberships/" + id + "/approve", ""), ErrorCode.UNAUTHENTICATED);
    assertError(
        post("/api/memberships/" + id + "/reject", "{\"reason\":\" \"}", ownerCookie),
        ErrorCode.INVALID_REQUEST);
    post("/api/memberships/" + id + "/reject", "{\"reason\":\"자격 확인 불가\"}", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("REJECTED"));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT rejection_reason FROM office_membership WHERE id = ?", String.class, id))
        .isEqualTo("자격 확인 불가");
  }

  @Test
  void 동시에_두_번_승인하면_하나만_성공한다() throws Exception {
    long id = pendingRequest(plainUser(), "AGENT");
    var pool = Executors.newFixedThreadPool(2);
    try {
      var a =
          pool.submit(
              () ->
                  post("/api/memberships/" + id + "/approve", "", ownerCookie)
                      .andReturn()
                      .getResponse()
                      .getStatus());
      var b =
          pool.submit(
              () ->
                  post("/api/memberships/" + id + "/approve", "", ownerCookie)
                      .andReturn()
                      .getResponse()
                      .getStatus());
      assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder(200, 409);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void 재신청은_거절된_행을_해결됨으로_바꾸고_새_대기_요청을_만든다() throws Exception {
    AppUser user = plainUser();
    Cookie cookie = plainCookie(user);
    long id = pendingRequest(user, "AGENT");
    post("/api/memberships/" + id + "/reject", "{\"reason\":\"사유\"}", ownerCookie);
    mockMvc
        .perform(get("/api/memberships/me").cookie(cookie))
        .andExpect(jsonPath("$.status").value("REJECTED"))
        .andExpect(jsonPath("$.rejectionReason").value("사유"))
        .andExpect(jsonPath("$.resolved").value(false));
    String url = "/api/memberships/" + id + "/reapplication-start";
    post(url, DEPUTY_BODY, cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PENDING"))
        .andExpect(jsonPath("$.role").value("DEPUTY"));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT resolved_at IS NOT NULL FROM office_membership WHERE id = ?",
                Boolean.class,
                id))
        .isTrue();
    assertError(post(url, DEPUTY_BODY, cookie), ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 재신청은_거절이_아니면_409이고_남의_행은_404이고_입력이_틀리면_400이다() throws Exception {
    AppUser user = plainUser();
    Cookie cookie = plainCookie(user);
    long pending = pendingRequest(user, "AGENT");
    assertError(
        post("/api/memberships/" + pending + "/reapplication-start", AGENT_BODY, cookie),
        ErrorCode.INVALID_TRANSITION);
    post("/api/memberships/" + pending + "/reject", "{\"reason\":\"사유\"}", ownerCookie);
    assertError(
        post(
            "/api/memberships/" + pending + "/reapplication-start",
            AGENT_BODY,
            plainCookie(plainUser())),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        post(
            "/api/memberships/" + pending + "/reapplication-start",
            "{\"role\":\"MANAGER\"}",
            cookie),
        ErrorCode.INVALID_REQUEST);
    assertError(
        post("/api/memberships/" + pending + "/reapplication-start", AGENT_BODY),
        ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 초대_메일_발송이_실패하면_커밋된_초대를_남기고_503을_돌려주며_재발송으로_다시_보낼_수_있다() throws Exception {
    AppUser target = plainUser();
    String invite = "{\"email\":\"" + target.getEmail() + "\",\"role\":\"AGENT\"}";
    org.mockito.Mockito.doThrow(
            new com.sairo.be.global.port.MailDeliveryException(false, true, "SES_503"))
        .when(stubMail)
        .send(org.mockito.ArgumentMatchers.any());

    assertError(
        post("/api/offices/current/memberships/invite", invite, ownerCookie),
        ErrorCode.EMAIL_DELIVERY_UNAVAILABLE);

    Long id =
        jdbcTemplate.queryForObject(
            "SELECT id FROM office_membership WHERE user_id = ? AND status = 'PENDING'",
            Long.class,
            target.getId());
    assertThat(id).isNotNull();
    org.mockito.Mockito.reset(stubMail);
    post("/api/memberships/" + id + "/invitation/resend", "", ownerCookie)
        .andExpect(status().isOk());
    assertThat(mailSender.sent()).anyMatch(mail -> mail.to().equals(target.getEmail()));
  }

  @Test
  void 초대는_대기_소속과_안내_메일을_만들고_수락_뒤_대표가_승인한다() throws Exception {
    AppUser target = plainUser();
    Cookie targetCookie = plainCookie(target);
    String invite = "{\"email\":\"" + target.getEmail() + "\",\"role\":\"AGENT\"}";
    var result =
        post("/api/offices/current/memberships/invite", invite, ownerCookie)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PENDING"))
            .andExpect(jsonPath("$.expiresAt").exists())
            .andReturn();
    long id = com.sairo.be.support.AuthFlowSupport.json(result).get("membershipId").asLong();
    assertThat(mailSender.sent()).anyMatch(mail -> mail.to().equals(target.getEmail()));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT invitation_expires_at - created_at FROM office_membership WHERE id = ?",
                String.class,
                id))
        .startsWith("7 days");
    assertError(
        post("/api/memberships/" + id + "/approve", "", ownerCookie), ErrorCode.INVALID_TRANSITION);
    post("/api/memberships/" + id + "/accept-invitation", AGENT_BODY, targetCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.invitationAcceptedAt").exists());
    post("/api/memberships/" + id + "/approve", "", ownerCookie).andExpect(status().isOk());
    assertThat(statusOf(id)).isEqualTo("APPROVED");
  }

  @Test
  void 초대와_재발송은_미납_제한_사무소에서_403이고_정상_구독이면_통과한다() throws Exception {
    AppUser target = plainUser();
    String invite = "{\"email\":\"" + target.getEmail() + "\",\"role\":\"AGENT\"}";
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status, past_due_since) VALUES (?, 'SOLO',"
            + " 'PAST_DUE_RESTRICTED', now() - interval '9 days')",
        office.getId());
    assertError(
        post("/api/offices/current/memberships/invite", invite, ownerCookie), ErrorCode.FORBIDDEN);
    long pending = invitation(plainUser(), false, 24);
    assertError(
        post("/api/memberships/" + pending + "/invitation/resend", "", ownerCookie),
        ErrorCode.FORBIDDEN);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership WHERE user_id = ?",
                Long.class,
                target.getId()))
        .isZero();

    jdbcTemplate.update(
        "UPDATE subscription SET status = 'ACTIVE', past_due_since = NULL WHERE office_id = ?",
        office.getId());
    post("/api/offices/current/memberships/invite", invite, ownerCookie)
        .andExpect(status().isCreated());
  }

  @Test
  void 초대는_없는_계정이면_404_이미_소속이_있으면_409_대표_역할이면_400_권한이_없으면_403이다() throws Exception {
    AppUser target = plainUser();
    String url = "/api/offices/current/memberships/invite";
    assertError(
            post(url, "{\"email\":\"none@example.com\",\"role\":\"AGENT\"}", ownerCookie),
            ErrorCode.RESOURCE_NOT_FOUND)
        .andExpect(jsonPath("$.fieldErrors[0].field").value("email"))
        .andExpect(jsonPath("$.fieldErrors[0].message").isNotEmpty());
    AppUser reference = plainUser();
    jdbcTemplate.update(
        "UPDATE app_user SET email = NULL, password_hash = NULL, email_verified_at = NULL,"
            + " kakao_provider_key = 'reference-only', kakao_reference_email ="
            + " 'reference@example.com' WHERE id = ?",
        reference.getId());
    assertError(
            post(url, "{\"email\":\"reference@example.com\",\"role\":\"AGENT\"}", ownerCookie),
            ErrorCode.RESOURCE_NOT_FOUND)
        .andExpect(jsonPath("$.fieldErrors[0].field").value("email"));
    assertError(
        post(url, "{\"email\":\"" + target.getEmail() + "\",\"role\":\"OWNER\"}", ownerCookie),
        ErrorCode.INVALID_REQUEST);
    assertError(
        post(url, "{\"email\":\"bad\",\"role\":\"AGENT\"}", ownerCookie),
        ErrorCode.INVALID_REQUEST);
    pendingRequest(target, "AGENT");
    assertError(
        post(url, "{\"email\":\"" + target.getEmail() + "\",\"role\":\"AGENT\"}", ownerCookie),
        ErrorCode.PENDING_MEMBERSHIP_EXISTS);
    Cookie agent = cookieOf(staffIn(OfficeMembershipRole.AGENT));
    assertError(
        post(url, "{\"email\":\"a@b.com\",\"role\":\"AGENT\"}", agent), ErrorCode.FORBIDDEN);
    assertError(
        post(url, "{\"email\":\"a@b.com\",\"role\":\"AGENT\"}", null), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 초대_수락은_초대가_아니거나_만료면_409_입력이_틀리면_400_남의_행은_404다() throws Exception {
    AppUser user = plainUser();
    Cookie cookie = plainCookie(user);
    long request = pendingRequest(user, "AGENT");
    assertError(
        post("/api/memberships/" + request + "/accept-invitation", AGENT_BODY, cookie),
        ErrorCode.INVALID_TRANSITION);
    AppUser other = plainUser();
    long expired = invitation(other, false, -1);
    assertError(
        post("/api/memberships/" + expired + "/accept-invitation", AGENT_BODY, plainCookie(other)),
        ErrorCode.INVALID_TRANSITION);
    AppUser third = plainUser();
    long live = invitation(third, false, 48);
    assertError(
        post(
            "/api/memberships/" + live + "/accept-invitation",
            "{\"role\":\"AGENT\"}",
            plainCookie(third)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        post("/api/memberships/" + live + "/accept-invitation", AGENT_BODY, cookie),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        post("/api/memberships/" + live + "/accept-invitation", AGENT_BODY),
        ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 초대_취소와_재발송은_대표가_대기_초대에만_할_수_있다() throws Exception {
    AppUser target = plainUser();
    long id = invitation(target, false, 1);
    mailSender.clear();
    post("/api/memberships/" + id + "/invitation/resend", "", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PENDING"))
        .andExpect(jsonPath("$.expiresAt").exists());
    assertThat(mailSender.sent()).hasSize(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT invitation_expires_at > now() + interval '6 days' FROM office_membership"
                    + " WHERE id = ?",
                Boolean.class,
                id))
        .isTrue();
    post("/api/memberships/" + id + "/invitation/cancel", "", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"));
    assertError(
        post("/api/memberships/" + id + "/invitation/cancel", "", ownerCookie),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        post("/api/memberships/" + id + "/invitation/resend", "", ownerCookie),
        ErrorCode.INVALID_TRANSITION);
    long request = pendingRequest(plainUser(), "AGENT");
    assertError(
        post("/api/memberships/" + request + "/invitation/cancel", "", ownerCookie),
        ErrorCode.INVALID_TRANSITION);
    var other = data().approvedStaff(OfficeMembershipRole.OWNER);
    long mine = invitation(plainUser(), false, 5);
    assertError(
        post("/api/memberships/" + mine + "/invitation/cancel", "", cookieOf(other)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        post(
            "/api/memberships/" + mine + "/invitation/resend",
            "",
            cookieOf(staffIn(OfficeMembershipRole.AGENT))),
        ErrorCode.FORBIDDEN);
    assertError(
        post("/api/memberships/" + mine + "/invitation/resend", ""), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 역할_변경은_재인증과_버전을_요구하고_세션에_바로_반영한다() throws Exception {
    addRosterAgent();
    var agent = staffIn(OfficeMembershipRole.AGENT);
    Cookie agentCookie = cookieOf(agent);
    long id = agent.membership().getId();
    String url = "/api/memberships/" + id + "/role";
    assertError(roleRequest(url, "DEPUTY", versionOf(id), ownerCookie), ErrorCode.STEP_UP_REQUIRED);
    grantStepUp(ownerCookie);
    assertError(
        roleRequest(url, "DEPUTY", versionOf(id) + 5, ownerCookie), ErrorCode.VERSION_CONFLICT);
    roleRequest(url, "DEPUTY", versionOf(id), ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("DEPUTY"))
        .andExpect(jsonPath("$.roleGroup").value("STAFF"))
        .andExpect(jsonPath("$.version").value(2));
    assertError(roleRequest(url, "AGENT", versionOf(id), ownerCookie), ErrorCode.STEP_UP_REQUIRED);
    assertThat(agentCookie).isNotNull();
  }

  private ResultActions roleRequest(String url, String role, long version, Cookie cookie)
      throws Exception {
    return mockMvc.perform(
        jsonPatch(url, "{\"role\":\"" + role + "\"}", cookie)
            .header("If-Match", String.valueOf(version)));
  }

  @Test
  void 역할_변경은_대표_지정과_대표_대상이면_400이고_권한_범위를_지킨다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    grantStepUp(ownerCookie);
    long id = agent.membership().getId();
    assertError(
        roleRequest("/api/memberships/" + id + "/role", "OWNER", versionOf(id), ownerCookie),
        ErrorCode.INVALID_REQUEST);
    long ownerId = owner.membership().getId();
    assertError(
        roleRequest(
            "/api/memberships/" + ownerId + "/role", "AGENT", versionOf(ownerId), ownerCookie),
        ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(
            jsonPatch("/api/memberships/" + id + "/role", "{\"role\":\"AGENT\"}", ownerCookie)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        roleRequest("/api/memberships/99999/role", "AGENT", 1, ownerCookie),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        roleRequest("/api/memberships/" + id + "/role", "DEPUTY", 1, cookieOf(agent)),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(jsonPatch("/api/memberships/" + id + "/role", "{\"role\":\"AGENT\"}")),
        ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 정지는_세션을_끊고_해제하면_다시_승인_상태가_된다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    Cookie agentCookie = cookieOf(agent);
    long id = agent.membership().getId();
    mockMvc.perform(get("/api/offices/current").cookie(agentCookie)).andExpect(status().isOk());
    post("/api/memberships/" + id + "/suspend", "{\"reason\":\"점검\"}", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUSPENDED"));
    assertError(
        mockMvc.perform(get("/api/offices/current").cookie(agentCookie)),
        ErrorCode.UNAUTHENTICATED);
    post("/api/memberships/" + id + "/reinstate", "", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT suspended_at IS NULL FROM office_membership WHERE id = ?",
                Boolean.class,
                id))
        .isTrue();
  }

  @Test
  void 정지와_해제는_상태가_맞지_않으면_409_유일한_대표는_LAST_OWNER_사유_누락은_400이다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    long id = agent.membership().getId();
    assertError(
        post("/api/memberships/" + id + "/reinstate", "", ownerCookie),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        post("/api/memberships/" + id + "/suspend", "{}", ownerCookie), ErrorCode.INVALID_REQUEST);
    post("/api/memberships/" + id + "/suspend", "{\"reason\":\"점검\"}", ownerCookie)
        .andExpect(status().isOk());
    assertError(
        post("/api/memberships/" + id + "/suspend", "{\"reason\":\"점검\"}", ownerCookie),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        post(
            "/api/memberships/" + owner.membership().getId() + "/suspend",
            "{\"reason\":\"x\"}",
            ownerCookie),
        ErrorCode.LAST_OWNER);
    assertError(
        post("/api/memberships/99999/suspend", "{\"reason\":\"x\"}", ownerCookie),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        post(
            "/api/memberships/" + id + "/suspend",
            "{\"reason\":\"x\"}",
            cookieOf(staffIn(OfficeMembershipRole.AGENT))),
        ErrorCode.FORBIDDEN);
    assertError(post("/api/memberships/" + id + "/reinstate", ""), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 회수는_재인증_뒤_사유와_함께_소속을_회수하고_204이며_세션을_끊는다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    Cookie agentCookie = cookieOf(agent);
    long id = agent.membership().getId();
    String url = "/api/memberships/" + id;
    assertError(
        mockMvc.perform(deleteWithBody(url, "{\"reason\":\"퇴사\"}", ownerCookie)),
        ErrorCode.STEP_UP_REQUIRED);
    grantStepUp(ownerCookie);
    mockMvc
        .perform(deleteWithBody(url, "{\"reason\":\"퇴사\"}", ownerCookie))
        .andExpect(status().isNoContent());
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT status, revoked_by_type, revocation_reason FROM office_membership WHERE id"
                    + " = ?",
                id))
        .containsEntry("status", "REVOKED")
        .containsEntry("revoked_by_type", "OWNER")
        .containsEntry("revocation_reason", "퇴사");
    assertError(
        mockMvc.perform(get("/api/offices/current").cookie(agentCookie)),
        ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 회수는_유일한_대표면_LAST_OWNER_사유가_없으면_400_상태가_맞지_않으면_409다() throws Exception {
    grantStepUp(ownerCookie);
    assertError(
        mockMvc.perform(
            deleteWithBody(
                "/api/memberships/" + owner.membership().getId(),
                "{\"reason\":\"x\"}",
                ownerCookie)),
        ErrorCode.LAST_OWNER);
    var agent = staffIn(OfficeMembershipRole.AGENT);
    String url = "/api/memberships/" + agent.membership().getId();
    assertError(mockMvc.perform(deleteWithBody(url, "{}", ownerCookie)), ErrorCode.INVALID_REQUEST);
    mockMvc
        .perform(deleteWithBody(url, "{\"reason\":\"퇴사\"}", ownerCookie))
        .andExpect(status().isNoContent());
    grantStepUp(ownerCookie);
    assertError(
        mockMvc.perform(deleteWithBody(url, "{\"reason\":\"퇴사\"}", ownerCookie)),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        mockMvc.perform(
            deleteWithBody("/api/memberships/99999", "{\"reason\":\"x\"}", ownerCookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            deleteWithBody(
                url, "{\"reason\":\"x\"}", cookieOf(staffIn(OfficeMembershipRole.AGENT)))),
        ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(withCsrf(delete(url))), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 나가기는_본인_소속을_회수하고_계정은_유지하며_유일한_대표는_409다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    Cookie agentCookie = cookieOf(agent);
    post("/api/memberships/me/leave", "", agentCookie).andExpect(status().isNoContent());
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT status, revoked_by_type FROM office_membership WHERE id = ?",
                agent.membership().getId()))
        .containsEntry("status", "REVOKED")
        .containsEntry("revoked_by_type", "SELF");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT account_status FROM app_user WHERE id = ?",
                String.class,
                agent.user().getId()))
        .isEqualTo("ACTIVE");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership_status_history WHERE to_status = 'REVOKED'"
                    + " AND changed_by_type = 'APPLICANT'",
                Long.class))
        .isEqualTo(1L);
    assertError(post("/api/memberships/me/leave", "", ownerCookie), ErrorCode.LAST_OWNER);
    assertError(
        post("/api/memberships/me/leave", "", plainCookie(plainUser())), ErrorCode.FORBIDDEN);
    assertError(post("/api/memberships/me/leave", ""), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 자진_종료한_직원은_이전_소속_권한_없이_새_사무소에_참여하고_그_대표가_승인한다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    Cookie agentCookie = cookieOf(agent);
    var destination = data().approvedStaff(OfficeMembershipRole.OWNER);
    registerOffice(destination);
    var thirdOffice = data().approvedStaff(OfficeMembershipRole.OWNER);
    registerOffice(thirdOffice);
    String apply = "/api/offices/" + destination.office().getId() + "/memberships";
    String otherApplication = "/api/offices/" + thirdOffice.office().getId() + "/memberships";

    assertError(post(apply, AGENT_BODY, agentCookie), ErrorCode.PENDING_MEMBERSHIP_EXISTS);
    post("/api/memberships/me/leave", "", agentCookie).andExpect(status().isNoContent());
    mockMvc
        .perform(get("/api/auth/context").cookie(agentCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.accessCondition").value("REMOVED"))
        .andExpect(jsonPath("$.removalReason").value("RESIGNED"))
        .andExpect(jsonPath("$.officeId").doesNotExist());

    var application =
        post(apply, AGENT_BODY, agentCookie)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PENDING"))
            .andReturn();
    long membershipId = AuthFlowSupport.json(application).get("membershipId").longValue();
    String approval = "/api/memberships/" + membershipId + "/approve";
    assertError(
        post(otherApplication, AGENT_BODY, agentCookie), ErrorCode.PENDING_MEMBERSHIP_EXISTS);
    assertError(post(approval, "", ownerCookie), ErrorCode.RESOURCE_NOT_FOUND);
    post(approval, "", cookieOf(destination))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    assertError(
        post(otherApplication, AGENT_BODY, agentCookie), ErrorCode.PENDING_MEMBERSHIP_EXISTS);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT office_id FROM office_membership WHERE user_id = ? AND status = 'APPROVED'",
                Long.class,
                agent.user().getId()))
        .isEqualTo(destination.office().getId());
    assertThat(statusOf(agent.membership().getId())).isEqualTo("REVOKED");
  }

  @Test
  void 구성원_상세는_대표만_보고_인계될_업무_건수를_주며_다른_사무소는_404다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    long id = agent.membership().getId();
    mockMvc
        .perform(get("/api/memberships/" + id).cookie(ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.membershipId").value(id))
        .andExpect(jsonPath("$.userId").value(agent.user().getId()))
        .andExpect(jsonPath("$.billable").value(true))
        .andExpect(jsonPath("$.assignedCounts.customers").value(0))
        .andExpect(jsonPath("$.assignedCounts.properties").value(0));
    var other = data().approvedStaff(OfficeMembershipRole.OWNER);
    assertError(
        mockMvc.perform(get("/api/memberships/" + id).cookie(cookieOf(other))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            get("/api/memberships/" + id).cookie(cookieOf(staffIn(OfficeMembershipRole.AGENT)))),
        ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(get("/api/memberships/" + id)), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 기한_정리는_30일_지난_요청과_7일_지난_초대만_만료시키고_이력을_남긴다() throws Exception {
    long stale = pendingRequest(plainUser(), "AGENT");
    jdbcTemplate.update(
        "UPDATE office_membership SET created_at = now() - interval '31 days' WHERE id = ?", stale);
    long fresh = pendingRequest(plainUser(), "AGENT");
    long overdueInvite = invitation(plainUser(), false, -1);
    long liveInvite = invitation(plainUser(), false, 5);
    assertThat(expiryService.expireOverdue()).isEqualTo(2);
    assertThat(statusOf(stale)).isEqualTo("EXPIRED");
    assertThat(statusOf(overdueInvite)).isEqualTo("EXPIRED");
    assertThat(statusOf(fresh)).isEqualTo("PENDING");
    assertThat(statusOf(liveInvite)).isEqualTo("PENDING");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership_status_history WHERE to_status = 'EXPIRED'"
                    + " AND changed_by_type = 'SYSTEM'",
                Long.class))
        .isEqualTo(2L);
  }

  private void addRosterAgent() {
    jdbcTemplate.update(
        "INSERT INTO employment_roster (office_id, person_name, legal_qualification,"
            + " employment_start_date, confirmation_source) VALUES (?, '김중개', 'AGENT',"
            + " current_date, 'MANUAL_ENTRY')",
        office.getId());
  }

  private List<String> securityNotices(long userId) {
    return jdbcTemplate.queryForList(
        "SELECT message FROM notification WHERE recipient_user_id = ? AND notification_type ="
            + " 'SECURITY_ALERT' ORDER BY id",
        String.class,
        userId);
  }

  private long invitationNoticeCount(long membershipId) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM notification WHERE notification_type = 'INVITATION'"
            + " AND target_type = 'MEMBERSHIP' AND target_id = ?",
        Long.class,
        membershipId);
  }

  private void insertInvitationNotice(AppUser user, long membershipId) {
    jdbcTemplate.update(
        "INSERT INTO notification (office_id, recipient_user_id, notification_type, message,"
            + " target_type, target_id) VALUES (?, ?, 'INVITATION', '초대했습니다', 'MEMBERSHIP', ?)",
        office.getId(),
        user.getId(),
        membershipId);
  }

  @Test
  void 강등은_5배_한도를_넘으면_409이고_역할과_담당을_바꾸지_않는다() throws Exception {
    for (int i = 0; i < 5; i++) {
      staffIn(OfficeMembershipRole.DEPUTY);
    }
    var agent = staffIn(OfficeMembershipRole.AGENT);
    long id = agent.membership().getId();
    long version = versionOf(id);
    grantStepUp(ownerCookie);
    assertError(
        roleRequest("/api/memberships/" + id + "/role", "DEPUTY", version, ownerCookie),
        ErrorCode.DEPUTY_QUOTA_EXCEEDED);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT role FROM office_membership WHERE id = ?", String.class, id))
        .isEqualTo("AGENT");
    assertThat(versionOf(id)).isEqualTo(version);
    assertThat(securityNotices(agent.user().getId())).isEmpty();
  }

  @Test
  void 강등은_명부_한도_안이면_통과하고_한도를_넘기는_열한_번째에서_막힌다() throws Exception {
    addRosterAgent();
    for (int i = 0; i < 10; i++) {
      var agent = staffIn(OfficeMembershipRole.AGENT);
      long id = agent.membership().getId();
      grantStepUp(ownerCookie);
      roleRequest("/api/memberships/" + id + "/role", "DEPUTY", versionOf(id), ownerCookie)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.role").value("DEPUTY"));
    }
    var eleventh = staffIn(OfficeMembershipRole.AGENT);
    long id = eleventh.membership().getId();
    grantStepUp(ownerCookie);
    assertError(
        roleRequest("/api/memberships/" + id + "/role", "DEPUTY", versionOf(id), ownerCookie),
        ErrorCode.DEPUTY_QUOTA_EXCEEDED);
  }

  @Test
  void 한도를_넘은_상태에서도_보조원을_공인중개사로_올리는_변경은_통과한다() throws Exception {
    var deputy = staffIn(OfficeMembershipRole.DEPUTY);
    long id = deputy.membership().getId();
    grantStepUp(ownerCookie);
    promoteRequest(
            id,
            "{\"role\":\"AGENT\",\"qualificationNumber\":\"서울-2020-0007\",\"ownerConfirmed\":true}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("AGENT"));
  }

  @Test
  void 보조원을_공인중개사로_올릴_때는_자격번호와_대표_확인이_없으면_거절하고_이력을_남긴다() throws Exception {
    var deputy = staffIn(OfficeMembershipRole.DEPUTY);
    long id = deputy.membership().getId();
    grantStepUp(ownerCookie);
    assertError(promoteRequest(id, "{\"role\":\"AGENT\"}"), ErrorCode.INVALID_REQUEST);
    assertError(
        promoteRequest(id, "{\"role\":\"AGENT\",\"qualificationNumber\":\"12-34\"}"),
        ErrorCode.INVALID_REQUEST);
    assertError(
        promoteRequest(id, "{\"role\":\"AGENT\",\"ownerConfirmed\":true}"),
        ErrorCode.INVALID_REQUEST);
    assertError(
        promoteRequest(
            id, "{\"role\":\"AGENT\",\"qualificationNumber\":\"???\",\"ownerConfirmed\":true}"),
        ErrorCode.INVALID_REQUEST);
    assertThat(versionOf(id)).isEqualTo(1);
    promoteRequest(
            id,
            "{\"role\":\"AGENT\",\"qualificationNumber\":\" 서울-2020-0007 \",\"ownerConfirmed\":true}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("AGENT"));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT qualification_number FROM office_membership WHERE id = ?",
                String.class,
                id))
        .isEqualTo("서울-2020-0007");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership_status_history WHERE membership_id = ?"
                    + " AND reason LIKE 'ROLE_PROMOTED_TO_AGENT%'",
                Integer.class, id))
        .isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT changed_by_membership_id FROM office_membership_status_history"
                    + " WHERE membership_id = ? AND reason LIKE 'ROLE_PROMOTED_TO_AGENT%'",
                Long.class, id))
        .isEqualTo(
            jdbcTemplate.queryForObject(
                "SELECT id FROM office_membership WHERE role = 'OWNER' AND office_id ="
                    + " (SELECT office_id FROM office_membership WHERE id = ?)",
                Long.class,
                id));
  }

  @Test
  void 형식이_맞지_않는_번호로_접수된_공인중개사_합류_요청은_승인하지_못한다() throws Exception {
    long id = pendingRequest(plainUser(), "AGENT");
    jdbcTemplate.update(
        "UPDATE office_membership SET qualification_number = '???' WHERE id = ?", id);
    assertError(
        post("/api/memberships/" + id + "/approve", "", ownerCookie), ErrorCode.INVALID_REQUEST);
  }

  private ResultActions promoteRequest(long id, String body) throws Exception {
    return mockMvc.perform(
        jsonPatch("/api/memberships/" + id + "/role", body, ownerCookie)
            .header("If-Match", String.valueOf(versionOf(id))));
  }

  @Test
  void 정지_해제는_최초_승인_시각을_바꾸지_않고_이력에_해제_시각을_남긴다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    long id = agent.membership().getId();
    jdbcTemplate.update(
        "UPDATE office_membership SET approved_at = now() - interval '10 days' WHERE id = ?", id);
    java.sql.Timestamp approvedAt =
        jdbcTemplate.queryForObject(
            "SELECT approved_at FROM office_membership WHERE id = ?", java.sql.Timestamp.class, id);
    post("/api/memberships/" + id + "/suspend", "{\"reason\":\"점검\"}", ownerCookie)
        .andExpect(status().isOk());
    post("/api/memberships/" + id + "/reinstate", "", ownerCookie).andExpect(status().isOk());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT approved_at FROM office_membership WHERE id = ?",
                java.sql.Timestamp.class,
                id))
        .isEqualTo(approvedAt);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership_status_history WHERE membership_id = ?"
                    + " AND from_status = 'SUSPENDED' AND to_status = 'APPROVED'",
                Long.class,
                id))
        .isEqualTo(1L);
    mockMvc
        .perform(get("/api/memberships/" + id).cookie(ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.approvedAt").exists());
  }

  @Test
  void 정지_해제_강등은_해당_구성원의_알림함에_알림을_남긴다() throws Exception {
    addRosterAgent();
    var agent = staffIn(OfficeMembershipRole.AGENT);
    long id = agent.membership().getId();
    long userId = agent.user().getId();
    post("/api/memberships/" + id + "/suspend", "{\"reason\":\"점검\"}", ownerCookie)
        .andExpect(status().isOk());
    assertThat(securityNotices(userId)).hasSize(1);
    assertThat(securityNotices(userId).get(0)).contains("접근을 정지했습니다").doesNotContain("점검");
    post("/api/memberships/" + id + "/reinstate", "", ownerCookie).andExpect(status().isOk());
    assertThat(securityNotices(userId)).hasSize(2);
    assertThat(securityNotices(userId).get(1)).contains("접근 정지를 풀었습니다");
    grantStepUp(ownerCookie);
    roleRequest("/api/memberships/" + id + "/role", "DEPUTY", versionOf(id), ownerCookie)
        .andExpect(status().isOk());
    assertThat(securityNotices(userId)).hasSize(3);
    assertThat(securityNotices(userId).get(2)).contains("중개보조원").contains("대표에게 인계되었습니다");
    assertThat(
            jdbcTemplate.queryForObject("SELECT count(*) FROM notification_delivery", Long.class))
        .isZero();
  }

  @Test
  void 사무소_이름이_사무소로_끝나면_알림_문구에서_사무소가_겹치지_않는다() throws Exception {
    jdbcTemplate.update("UPDATE office SET name = '가나다공인중개사사무소' WHERE id = ?", office.getId());
    var agent = staffIn(OfficeMembershipRole.AGENT);
    post(
            "/api/memberships/" + agent.membership().getId() + "/suspend",
            "{\"reason\":\"점검\"}",
            ownerCookie)
        .andExpect(status().isOk());
    assertThat(securityNotices(agent.user().getId()).get(0))
        .startsWith("가나다공인중개사사무소에서")
        .doesNotContain("사무소 사무소");
  }

  @Test
  void 초대를_취소하면_초대_알림을_알림함에서_거둔다() throws Exception {
    AppUser target = plainUser();
    var result =
        post(
                "/api/offices/current/memberships/invite",
                "{\"email\":\"" + target.getEmail() + "\",\"role\":\"AGENT\"}",
                ownerCookie)
            .andExpect(status().isCreated())
            .andReturn();
    long id = com.sairo.be.support.AuthFlowSupport.json(result).get("membershipId").asLong();
    assertThat(invitationNoticeCount(id)).isEqualTo(1);
    post("/api/memberships/" + id + "/invitation/cancel", "", ownerCookie)
        .andExpect(status().isOk());
    assertThat(invitationNoticeCount(id)).isZero();
  }

  @Test
  void 초대_만료_정리와_초대받은_사람의_취소도_초대_알림을_거둔다() throws Exception {
    AppUser expiring = plainUser();
    long overdue = invitation(expiring, false, -1);
    insertInvitationNotice(expiring, overdue);
    AppUser declining = plainUser();
    long declined = invitation(declining, false, 5);
    insertInvitationNotice(declining, declined);
    AppUser waiting = plainUser();
    long live = invitation(waiting, false, 5);
    insertInvitationNotice(waiting, live);
    expiryService.expireOverdue();
    assertThat(invitationNoticeCount(overdue)).isZero();
    post("/api/memberships/" + declined + "/cancel", "", plainCookie(declining))
        .andExpect(status().isOk());
    assertThat(invitationNoticeCount(declined)).isZero();
    assertThat(invitationNoticeCount(live)).isEqualTo(1);
  }

  @Test
  void 거절_뒤_미해결인_사용자도_초대할_수_있고_거절_행은_해결됨으로_바뀐다() throws Exception {
    AppUser target = plainUser();
    long rejected = pendingRequest(target, "AGENT");
    post("/api/memberships/" + rejected + "/reject", "{\"reason\":\"사유\"}", ownerCookie)
        .andExpect(status().isOk());
    var result =
        post(
                "/api/offices/current/memberships/invite",
                "{\"email\":\"" + target.getEmail() + "\",\"role\":\"AGENT\"}",
                ownerCookie)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PENDING"))
            .andReturn();
    long invited = com.sairo.be.support.AuthFlowSupport.json(result).get("membershipId").asLong();
    assertThat(invited).isNotEqualTo(rejected);
    assertThat(statusOf(rejected)).isEqualTo("REJECTED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT resolved_at IS NOT NULL FROM office_membership WHERE id = ?",
                Boolean.class,
                rejected))
        .isTrue();
    assertError(
        post(
            "/api/offices/current/memberships/invite",
            "{\"email\":\"" + target.getEmail() + "\",\"role\":\"AGENT\"}",
            ownerCookie),
        ErrorCode.PENDING_MEMBERSHIP_EXISTS);
  }

  private long revokedMembership(AppUser user, String revokedBy) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO office_membership (office_id, user_id, role, status, request_source,"
            + " approved_at, revoked_at, revoked_by_type, revocation_reason, qualification_number,"
            + " employment_report_confirmed, training_confirmed) VALUES (?, ?, 'AGENT', 'REVOKED',"
            + " 'REQUEST', now(), now(), ?, '사유', '서울-1', true, true) RETURNING id",
        Long.class,
        office.getId(),
        user.getId(),
        revokedBy);
  }

  @Test
  void 회수된_소속이_있는_사용자도_같은_사무소에서_다시_초대할_수_있고_이력_행은_남는다() throws Exception {
    AppUser target = plainUser();
    long revoked = revokedMembership(target, "OWNER");
    post(
            "/api/offices/current/memberships/invite",
            "{\"email\":\"" + target.getEmail() + "\",\"role\":\"AGENT\"}",
            ownerCookie)
        .andExpect(status().isCreated());
    assertThat(statusOf(revoked)).isEqualTo("REVOKED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership WHERE office_id = ? AND user_id = ?",
                Long.class,
                office.getId(),
                target.getId()))
        .isEqualTo(2L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership WHERE office_id = ? AND user_id = ? AND"
                    + " status = 'PENDING' AND request_source = 'INVITE'",
                Long.class,
                office.getId(),
                target.getId()))
        .isEqualTo(1L);
  }

  @Test
  void 나가기로_회수된_사용자는_같은_사무소에_다시_참여_요청을_할_수_있다() throws Exception {
    AppUser target = plainUser();
    long left = revokedMembership(target, "SELF");
    String url = "/api/offices/" + office.getId() + "/memberships";
    Cookie cookie = plainCookie(target);
    post(url, AGENT_BODY, cookie).andExpect(status().isCreated());
    assertThat(statusOf(left)).isEqualTo("REVOKED");
    assertError(post(url, AGENT_BODY, cookie), ErrorCode.PENDING_MEMBERSHIP_EXISTS);
  }

  @Test
  void 회수_이력이_있어도_열린_소속이_있으면_초대는_여전히_409다() throws Exception {
    AppUser target = plainUser();
    revokedMembership(target, "OWNER");
    pendingRequest(target, "AGENT");
    assertError(
        post(
            "/api/offices/current/memberships/invite",
            "{\"email\":\"" + target.getEmail() + "\",\"role\":\"AGENT\"}",
            ownerCookie),
        ErrorCode.PENDING_MEMBERSHIP_EXISTS);
  }

  @Test
  void 다른_사무소_대표는_구성원_관리_모든_경로에서_404이고_상태는_그대로다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    long id = agent.membership().getId();
    long pending = pendingRequest(plainUser(), "AGENT");
    Cookie otherOwner = cookieOf(data().approvedStaff(OfficeMembershipRole.OWNER));
    grantStepUp(otherOwner);

    assertError(
        post("/api/memberships/" + pending + "/reject", "{\"reason\":\"x\"}", otherOwner),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        post("/api/memberships/" + id + "/suspend", "{\"reason\":\"x\"}", otherOwner),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        post("/api/memberships/" + id + "/reinstate", "", otherOwner),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        post("/api/memberships/" + id + "/invitation/resend", "", otherOwner),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        roleRequest("/api/memberships/" + id + "/role", "DEPUTY", versionOf(id), otherOwner),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(deleteWithBody("/api/memberships/" + id, "{\"reason\":\"x\"}", otherOwner)),
        ErrorCode.RESOURCE_NOT_FOUND);

    assertThat(statusOf(id)).isEqualTo("APPROVED");
    assertThat(statusOf(pending)).isEqualTo("PENDING");
  }

  @Test
  void 대표가_아닌_구성원은_구성원_관리_경로에_접근하면_403이다() throws Exception {
    long id = staffIn(OfficeMembershipRole.AGENT).membership().getId();
    long pending = pendingRequest(plainUser(), "AGENT");
    for (OfficeMembershipRole role :
        new OfficeMembershipRole[] {OfficeMembershipRole.AGENT, OfficeMembershipRole.DEPUTY}) {
      Cookie member = cookieOf(staffIn(role));
      assertError(
          post("/api/memberships/" + pending + "/reject", "{\"reason\":\"x\"}", member),
          ErrorCode.FORBIDDEN);
      assertError(
          post("/api/memberships/" + id + "/suspend", "{\"reason\":\"x\"}", member),
          ErrorCode.FORBIDDEN);
      assertError(post("/api/memberships/" + id + "/reinstate", "", member), ErrorCode.FORBIDDEN);
      assertError(
          post("/api/memberships/" + id + "/invitation/resend", "", member), ErrorCode.FORBIDDEN);
      assertError(
          post("/api/memberships/" + id + "/invitation/cancel", "", member), ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(get("/api/memberships/" + id).cookie(member)), ErrorCode.FORBIDDEN);
      assertError(
          roleRequest("/api/memberships/" + id + "/role", "DEPUTY", versionOf(id), member),
          ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(deleteWithBody("/api/memberships/" + id, "{\"reason\":\"x\"}", member)),
          ErrorCode.FORBIDDEN);
    }
    assertThat(statusOf(id)).isEqualTo("APPROVED");
    assertThat(statusOf(pending)).isEqualTo("PENDING");
  }

  private String roleOf(long membershipId) {
    return jdbcTemplate.queryForObject(
        "SELECT role FROM office_membership WHERE id = ?", String.class, membershipId);
  }

  private Boolean confirmationUnset(long userId) {
    return jdbcTemplate.queryForObject(
        "SELECT employment_report_confirmed IS NULL AND training_confirmed IS NULL"
            + " FROM office_membership WHERE user_id = ?",
        Boolean.class,
        userId);
  }

  private String qualificationOfUser(long userId) {
    return jdbcTemplate.queryForObject(
        "SELECT qualification_number FROM office_membership WHERE user_id = ?",
        String.class,
        userId);
  }

  @Test
  void 직원_합류_요청은_역할을_생략하거나_STAFF면_번호_없이도_AGENT로_받고_확인값을_지어내지_않는다() throws Exception {
    String url = "/api/offices/" + office.getId() + "/memberships";
    AppUser first = null;
    for (String body : new String[] {"{}", "{\"role\":\"STAFF\"}"}) {
      AppUser applicant = plainUser();
      first = first == null ? applicant : first;
      post(url, body, plainCookie(applicant))
          .andExpect(status().isCreated())
          .andExpect(jsonPath("$.role").value("AGENT"))
          .andExpect(jsonPath("$.roleGroup").value("STAFF"));
      assertThat(qualificationOfUser(applicant.getId())).isNull();
      assertThat(confirmationUnset(applicant.getId())).isTrue();
    }
    mockMvc
        .perform(get("/api/memberships/me").cookie(plainCookie(first)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("AGENT"))
        .andExpect(jsonPath("$.roleGroup").value("STAFF"));
  }

  @Test
  void 신청자가_번호를_입력했어도_대표가_중개보조원으로_확인하면_그_신분으로_승인한다() throws Exception {
    AppUser applicant = plainUser();
    var result =
        post(
                "/api/offices/" + office.getId() + "/memberships",
                "{\"qualificationNumber\":\"서울-2020-0011\","
                    + "\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}",
                plainCookie(applicant))
            .andExpect(status().isCreated())
            .andReturn();
    long id = com.sairo.be.support.AuthFlowSupport.json(result).get("membershipId").asLong();
    post("/api/memberships/" + id + "/approve", "{\"legalStatus\":\"ASSISTANT\"}", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("DEPUTY"));
    assertThat(roleOf(id)).isEqualTo("DEPUTY");
  }

  @Test
  void 승인_본문의_신분_값이_허용값이_아니면_거절하고_요청은_대기로_남는다() throws Exception {
    AppUser applicant = plainUser();
    var result =
        post("/api/offices/" + office.getId() + "/memberships", "{}", plainCookie(applicant))
            .andExpect(status().isCreated())
            .andReturn();
    long id = com.sairo.be.support.AuthFlowSupport.json(result).get("membershipId").asLong();

    post("/api/memberships/" + id + "/approve", "{\"legalStatus\":\"DEPUTY\"}", ownerCookie)
        .andExpect(status().isBadRequest());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_membership WHERE id = ?", String.class, id))
        .isEqualTo("PENDING");
    post("/api/memberships/" + id + "/approve", "{\"legalStatus\":\"ASSISTANT\"}", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("DEPUTY"));
  }

  @Test
  void 대표가_중개보조원으로_확인해_승인하면_5배_한도와_역할이_적용된다() throws Exception {
    for (int i = 0; i < 5; i++) {
      staffIn(OfficeMembershipRole.DEPUTY);
    }
    AppUser applicant = plainUser();
    var result =
        post("/api/offices/" + office.getId() + "/memberships", "{}", plainCookie(applicant))
            .andExpect(status().isCreated())
            .andReturn();
    long id = com.sairo.be.support.AuthFlowSupport.json(result).get("membershipId").asLong();

    assertError(
        post("/api/memberships/" + id + "/approve", "{\"legalStatus\":\"ASSISTANT\"}", ownerCookie),
        ErrorCode.DEPUTY_QUOTA_EXCEEDED);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT role || ':' || status FROM office_membership WHERE id = ?",
                String.class,
                id))
        .isEqualTo("AGENT:PENDING");
    post("/api/memberships/" + id + "/approve", "", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("AGENT"));
  }

  @Test
  void 일반_경로로_합류한_직원은_중개보조원_5배_한도에_막히지_않고_승인_뒤_고객_목록을_쓴다() throws Exception {
    for (int i = 0; i < 5; i++) {
      staffIn(OfficeMembershipRole.DEPUTY);
    }
    AppUser applicant = plainUser();
    Cookie applicantCookie = plainCookie(applicant);
    var result =
        post("/api/offices/" + office.getId() + "/memberships", "{}", applicantCookie)
            .andExpect(status().isCreated())
            .andReturn();
    long id = com.sairo.be.support.AuthFlowSupport.json(result).get("membershipId").asLong();
    post("/api/memberships/" + id + "/approve", "", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("AGENT"))
        .andExpect(jsonPath("$.status").value("APPROVED"));
    assertThat(qualificationOfUser(applicant.getId())).isNull();
    assertThat(confirmationUnset(applicant.getId())).isTrue();
    assertThat(
            mockMvc
                .perform(get("/api/customers").cookie(applicantCookie))
                .andReturn()
                .getResponse()
                .getStatus())
        .isEqualTo(200);
  }

  @Test
  void 중개보조원_초대를_일반_수락할_때_입력한_자격번호는_버려지지_않는다() throws Exception {
    AppUser target = plainUser();
    var invited =
        post(
                "/api/offices/current/memberships/invite",
                "{\"email\":\"" + target.getEmail() + "\",\"role\":\"DEPUTY\"}",
                ownerCookie)
            .andExpect(status().isCreated())
            .andReturn();
    long id = com.sairo.be.support.AuthFlowSupport.json(invited).get("membershipId").asLong();
    post(
            "/api/memberships/" + id + "/accept-invitation",
            "{\"qualificationNumber\":\"서울-2020-0011\","
                + "\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}",
            plainCookie(target))
        .andExpect(status().isOk());
    assertThat(roleOf(id)).isEqualTo("DEPUTY");
    assertThat(qualificationOfUser(target.getId())).isEqualTo("서울-2020-0011");
  }

  @Test
  void 일반_경로의_재신청도_번호_없이_AGENT로_다시_받는다() throws Exception {
    AppUser user = plainUser();
    Cookie cookie = plainCookie(user);
    long id = pendingRequest(user, "AGENT");
    post("/api/memberships/" + id + "/reject", "{\"reason\":\"사유\"}", ownerCookie)
        .andExpect(status().isOk());
    post("/api/memberships/" + id + "/reapplication-start", "{}", cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PENDING"))
        .andExpect(jsonPath("$.role").value("AGENT"));
  }

  @Test
  void 일반_경로에서_번호를_주면_형식만_보고_저장하며_확인된_값으로_취급하지_않는다() throws Exception {
    String url = "/api/offices/" + office.getId() + "/memberships";
    Cookie rejected = plainCookie(plainUser());
    assertError(
        post(url, "{\"qualificationNumber\":\"???\"}", rejected), ErrorCode.INVALID_REQUEST);
    assertError(
        post(
            url,
            "{\"role\":\"STAFF\",\"qualificationNumber\":\"" + "1".repeat(31) + "\"}",
            rejected),
        ErrorCode.INVALID_REQUEST);

    AppUser applicant = plainUser();
    var result =
        post(url, "{\"qualificationNumber\":\" 서울-2020-0007 \"}", plainCookie(applicant))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.role").value("AGENT"))
            .andReturn();
    long id = com.sairo.be.support.AuthFlowSupport.json(result).get("membershipId").asLong();
    assertThat(qualificationOfUser(applicant.getId())).isEqualTo("서울-2020-0007");
    assertThat(confirmationUnset(applicant.getId())).isTrue();
    post("/api/memberships/" + id + "/approve", "", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("AGENT"));
    assertThat(qualificationOfUser(applicant.getId())).isEqualTo("서울-2020-0007");
    assertThat(confirmationUnset(applicant.getId())).isTrue();
  }

  @Test
  void 일반_경로는_확인값을_보내면_요청값_그대로_저장한다() throws Exception {
    AppUser applicant = plainUser();
    post(
            "/api/offices/" + office.getId() + "/memberships",
            "{\"employmentReportConfirmed\":false,\"trainingConfirmed\":true}",
            plainCookie(applicant))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.role").value("AGENT"));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT employment_report_confirmed = false AND training_confirmed = true"
                    + " FROM office_membership WHERE user_id = ?",
                Boolean.class,
                applicant.getId()))
        .isTrue();
  }

  @Test
  void 직원_합류_요청은_모르는_역할이면_400이고_자격번호만_있는_명시_DEPUTY는_지금처럼_400이다() throws Exception {
    String url = "/api/offices/" + office.getId() + "/memberships";
    Cookie cookie = plainCookie(plainUser());
    assertError(
        post(
            url,
            "{\"role\":\"MANAGER\",\"qualificationNumber\":\"1\",\"employmentReportConfirmed\":true,"
                + "\"trainingConfirmed\":true}",
            cookie),
        ErrorCode.INVALID_REQUEST);
    assertError(
        post(
            url,
            "{\"role\":\"DEPUTY\",\"qualificationNumber\":\"1\",\"employmentReportConfirmed\":true,"
                + "\"trainingConfirmed\":true}",
            cookie),
        ErrorCode.INVALID_REQUEST);
    assertError(
        post(
            url,
            "{\"role\":\"AGENT\",\"qualificationNumber\":\"1\",\"employmentReportConfirmed\":false,"
                + "\"trainingConfirmed\":true}",
            cookie),
        ErrorCode.INVALID_REQUEST);
  }

  @Test
  void 역할을_생략하거나_STAFF로_보낸_초대는_수락할_때_번호_유무와_관계없이_AGENT로_남고_대표가_승인한다() throws Exception {
    String url = "/api/offices/current/memberships/invite";
    AppUser withNumber = plainUser();
    AppUser withoutNumber = plainUser();
    var first =
        post(url, "{\"email\":\"" + withNumber.getEmail() + "\"}", ownerCookie)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.roleGroup").value("STAFF"))
            .andReturn();
    var second =
        post(
                url,
                "{\"email\":\"" + withoutNumber.getEmail() + "\",\"role\":\"STAFF\"}",
                ownerCookie)
            .andExpect(status().isCreated())
            .andReturn();
    long firstId = com.sairo.be.support.AuthFlowSupport.json(first).get("membershipId").asLong();
    long secondId = com.sairo.be.support.AuthFlowSupport.json(second).get("membershipId").asLong();
    assertThat(roleOf(firstId)).isEqualTo("AGENT");
    assertThat(roleOf(secondId)).isEqualTo("AGENT");

    post(
            "/api/memberships/" + firstId + "/accept-invitation",
            "{\"qualificationNumber\":\"서울-2020-0009\"}",
            plainCookie(withNumber))
        .andExpect(status().isOk());
    post("/api/memberships/" + secondId + "/accept-invitation", "{}", plainCookie(withoutNumber))
        .andExpect(status().isOk());
    assertThat(roleOf(firstId)).isEqualTo("AGENT");
    assertThat(roleOf(secondId)).isEqualTo("AGENT");
    assertThat(qualificationOfUser(withNumber.getId())).isEqualTo("서울-2020-0009");
    assertThat(qualificationOfUser(withoutNumber.getId())).isNull();
    assertThat(confirmationUnset(withNumber.getId())).isTrue();
    assertThat(confirmationUnset(withoutNumber.getId())).isTrue();
    post("/api/memberships/" + firstId + "/approve", "", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("AGENT"))
        .andExpect(jsonPath("$.roleGroup").value("STAFF"));
    post("/api/memberships/" + secondId + "/approve", "", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("AGENT"));
  }

  @Test
  void 역할을_생략한_초대를_번호_없이_수락해도_AGENT라_중개보조원_5배_한도에_막히지_않는다() throws Exception {
    AppUser target = plainUser();
    var invited =
        post(
                "/api/offices/current/memberships/invite",
                "{\"email\":\"" + target.getEmail() + "\"}",
                ownerCookie)
            .andExpect(status().isCreated())
            .andReturn();
    long id = com.sairo.be.support.AuthFlowSupport.json(invited).get("membershipId").asLong();
    post("/api/memberships/" + id + "/accept-invitation", "{}", plainCookie(target))
        .andExpect(status().isOk());
    for (int i = 0; i < 5; i++) {
      staffIn(OfficeMembershipRole.DEPUTY);
    }
    post("/api/memberships/" + id + "/approve", "", ownerCookie).andExpect(status().isOk());
    assertThat(statusOf(id)).isEqualTo("APPROVED");
    assertThat(roleOf(id)).isEqualTo("AGENT");
  }

  @Test
  void 명시한_중개보조원_초대를_수락해도_5배_한도는_승인에서_막는다() throws Exception {
    AppUser target = plainUser();
    var invited =
        post(
                "/api/offices/current/memberships/invite",
                "{\"email\":\"" + target.getEmail() + "\",\"role\":\"DEPUTY\"}",
                ownerCookie)
            .andExpect(status().isCreated())
            .andReturn();
    long id = com.sairo.be.support.AuthFlowSupport.json(invited).get("membershipId").asLong();
    post("/api/memberships/" + id + "/accept-invitation", "{}", plainCookie(target))
        .andExpect(status().isOk());
    for (int i = 0; i < 5; i++) {
      staffIn(OfficeMembershipRole.DEPUTY);
    }
    assertError(
        post("/api/memberships/" + id + "/approve", "", ownerCookie),
        ErrorCode.DEPUTY_QUOTA_EXCEEDED);
    assertThat(statusOf(id)).isEqualTo("PENDING");
  }

  @Test
  void 대표_세션의_역할_묶음은_OWNER이고_구성원_목록은_직원을_STAFF로_묶는다() throws Exception {
    staffIn(OfficeMembershipRole.AGENT);
    staffIn(OfficeMembershipRole.DEPUTY);
    mockMvc
        .perform(get("/api/offices/current/memberships").cookie(ownerCookie))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.items[?(@.role=='OWNER')].roleGroup")
                .value(org.hamcrest.Matchers.hasItem("OWNER")))
        .andExpect(
            jsonPath("$.items[?(@.role=='AGENT')].roleGroup")
                .value(org.hamcrest.Matchers.hasItem("STAFF")))
        .andExpect(
            jsonPath("$.items[?(@.role=='DEPUTY')].roleGroup")
                .value(org.hamcrest.Matchers.hasItem("STAFF")));
  }

  @Test
  void 명시한_중개보조원_초대는_일반_수락에서도_올라가지_않고_명시_DEPUTY_수락에_번호를_주면_400이다() throws Exception {
    AppUser target = plainUser();
    var invited =
        post(
                "/api/offices/current/memberships/invite",
                "{\"email\":\"" + target.getEmail() + "\",\"role\":\"DEPUTY\"}",
                ownerCookie)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.role").value("DEPUTY"))
            .andReturn();
    long id = com.sairo.be.support.AuthFlowSupport.json(invited).get("membershipId").asLong();
    assertError(
        post(
            "/api/memberships/" + id + "/accept-invitation",
            "{\"role\":\"DEPUTY\",\"qualificationNumber\":\"서울-2020-0011\","
                + "\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}",
            plainCookie(target)),
        ErrorCode.INVALID_REQUEST);
    assertThat(roleOf(id)).isEqualTo("DEPUTY");
    post(
            "/api/memberships/" + id + "/accept-invitation",
            "{\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}",
            plainCookie(target))
        .andExpect(status().isOk());
    assertThat(roleOf(id)).isEqualTo("DEPUTY");
  }

  @Test
  void 수락_본문의_모르는_역할은_400이고_AGENT_초대는_역할을_생략하고_번호가_없어도_AGENT로_남는다() throws Exception {
    AppUser target = plainUser();
    var invited =
        post(
                "/api/offices/current/memberships/invite",
                "{\"email\":\"" + target.getEmail() + "\",\"role\":\"AGENT\"}",
                ownerCookie)
            .andExpect(status().isCreated())
            .andReturn();
    long id = com.sairo.be.support.AuthFlowSupport.json(invited).get("membershipId").asLong();
    assertError(
        post(
            "/api/memberships/" + id + "/accept-invitation",
            "{\"role\":\"MANAGER\",\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}",
            plainCookie(target)),
        ErrorCode.INVALID_REQUEST);
    assertThat(roleOf(id)).isEqualTo("AGENT");
    post(
            "/api/memberships/" + id + "/accept-invitation",
            "{\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}",
            plainCookie(target))
        .andExpect(status().isOk());
    assertThat(roleOf(id)).isEqualTo("AGENT");
  }

  @Test
  void 명시한_AGENT_수락은_이전처럼_번호가_없으면_400이고_저장_역할을_따른다() throws Exception {
    AppUser target = plainUser();
    var invited =
        post(
                "/api/offices/current/memberships/invite",
                "{\"email\":\"" + target.getEmail() + "\"}",
                ownerCookie)
            .andExpect(status().isCreated())
            .andReturn();
    long id = com.sairo.be.support.AuthFlowSupport.json(invited).get("membershipId").asLong();
    assertError(
        post(
            "/api/memberships/" + id + "/accept-invitation",
            "{\"role\":\"AGENT\",\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}",
            plainCookie(target)),
        ErrorCode.INVALID_REQUEST);
    assertThat(roleOf(id)).isEqualTo("AGENT");
  }

  @Test
  void 승인된_AGENT는_고객_목록을_쓰고_번호_없는_DEPUTY는_403이다() throws Exception {
    Cookie agent = cookieOf(staffIn(OfficeMembershipRole.AGENT));
    Cookie deputy = cookieOf(staffIn(OfficeMembershipRole.DEPUTY));
    assertError(mockMvc.perform(get("/api/customers").cookie(deputy)), ErrorCode.FORBIDDEN);
    assertThat(
            mockMvc
                .perform(get("/api/customers").cookie(agent))
                .andReturn()
                .getResponse()
                .getStatus())
        .isNotEqualTo(403);
  }

  @Test
  void 가입_여부를_감추는_초대가_꺼져_있으면_새_주소는_404이고_초대_응답에_접수_번호가_없다() throws Exception {
    assertError(
        mockMvc.perform(get("/api/offices/current/invitations").cookie(ownerCookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        post("/api/offices/current/invitations/1/cancel", "", ownerCookie),
        ErrorCode.RESOURCE_NOT_FOUND);
    AppUser invitee = plainUser();
    post(
            "/api/offices/current/memberships/invite",
            "{\"role\":\"AGENT\",\"email\":\"" + invitee.getEmail() + "\"}",
            ownerCookie)
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.membershipId").isNumber())
        .andExpect(jsonPath("$.invitationId").doesNotExist());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership_invitation", Long.class))
        .isZero();
  }

  @Test
  void 검증_오류_메시지는_요청_언어와_관계없이_한국어다() throws Exception {
    for (String language : new String[] {"en-US", "ko-KR"}) {
      mockMvc
          .perform(
              jsonPost(
                      "/api/offices/current/memberships/invite",
                      "{\"role\":\"AGENT\",\"email\":\"\"}",
                      ownerCookie)
                  .header("Accept-Language", language))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.fieldErrors[0].field").value("email"))
          .andExpect(jsonPath("$.fieldErrors[0].code").value("REQUIRED"))
          .andExpect(jsonPath("$.fieldErrors[0].message").value("필수 입력입니다."));
    }
    mockMvc
        .perform(
            jsonPost(
                "/api/offices/current/memberships/invite",
                "{\"email\":\"not-an-email\",\"role\":\"AGENT\"}",
                ownerCookie))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.fieldErrors[0].field").value("email"))
        .andExpect(jsonPath("$.fieldErrors[0].message").value("이메일 형식이 올바르지 않습니다."));
  }
}
