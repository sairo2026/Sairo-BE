package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsIntegrationTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
class OfficeOnsiteApprovalIntegrationTest extends OpsIntegrationTestBase {

  private static final String REP_NAME = "홍대표";
  private static final String REP_PHONE = "02-123-4567";

  private Operator recorder;
  private Operator approver;
  private Operator thirdReviewer;
  private Cookie recorderSession;
  private Cookie approverSession;
  private Cookie thirdSession;
  private int sequence;

  @BeforeEach
  void createReviewers() {
    recorder = createOperator("8101001", "기록자", OperatorRole.REVIEW);
    approver = createOperator("8101002", "승인자", OperatorRole.REVIEW);
    thirdReviewer = createOperator("8101003", "제삼자", OperatorRole.REVIEW);
    recorderSession = operatorSession(recorder);
    approverSession = operatorSession(approver);
    thirdSession = operatorSession(thirdReviewer);
    stepUp(recorderSession);
    stepUp(approverSession);
    stepUp(thirdSession);
  }

  private AppUser applicant() {
    sequence++;
    AppUser user = appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build());
    jdbcTemplate.update(
        "UPDATE app_user SET name = ?, phone = ? WHERE id = ?", REP_NAME, REP_PHONE, user.getId());
    return user;
  }

  private long registration(long applicantId, String status) {
    sequence++;
    return jdbcTemplate.queryForObject(
        "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
            + " registration_authority, real_estate_license_number,"
            + " business_registration_number, requested_office_name,"
            + " requested_representative_name, requested_representative_phone,"
            + " requested_address, applicant_registration_relation) VALUES (?, ?, 'INDIVIDUAL',"
            + " '서울특별시 종로구', ?, ?, '사이로공인중개사', ?, ?, '서울 종로구 1', 'REPRESENTATIVE')"
            + " RETURNING id",
        Long.class,
        applicantId,
        status,
        "LIC-" + sequence,
        String.format("%010d", 3_100_000_000L + sequence),
        REP_NAME,
        REP_PHONE);
  }

  private Map<String, Object> registrationRow(long id) {
    return jdbcTemplate.queryForMap("SELECT * FROM office_registration WHERE id = ?", id);
  }

  private ResultActions post(String path, String body, Cookie cookie) throws Exception {
    return mockMvc.perform(cookie == null ? jsonPost(path, body) : jsonPost(path, body, cookie));
  }

  private ResultActions proposeFor(long registrationId, Cookie cookie) throws Exception {
    Map<String, Object> row = registrationRow(registrationId);
    return post(
        "/api/ops/office-onsite-designations",
        "{\"registrationAuthority\":\""
            + row.get("registration_authority")
            + "\",\"realEstateLicenseNumber\":\""
            + row.get("real_estate_license_number")
            + "\",\"businessRegistrationNumber\":\""
            + row.get("business_registration_number")
            + "\",\"reasonNote\":\"직접 방문한 초기 고객\"}",
        cookie);
  }

  private long designate(long registrationId) throws Exception {
    String body =
        proposeFor(registrationId, recorderSession)
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    long id = Long.parseLong(body.replaceAll("(?s).*\"designationId\":(\\d+).*", "$1"));
    post("/api/ops/office-onsite-designations/" + id + "/approve", "", approverSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    return id;
  }

  private String checkBody(
      String decision,
      String lookup,
      String businessStatus,
      boolean representativeAuthority,
      String name,
      String phone) {
    return "{\"decision\":\""
        + decision
        + "\",\"officialSourceType\":\"OTHER_OFFICIAL\",\"officialLookupResult\":\""
        + lookup
        + "\",\"officialCheckedAt\":\""
        + Instant.now().minusSeconds(600)
        + "\",\"businessStatus\":\""
        + businessStatus
        + "\",\"checks\":{\"licenseNumberVerified\":true,\"businessStatusVerified\":true,"
        + "\"representativeAuthorityVerified\":"
        + representativeAuthority
        + ",\"identityVerified\":true},\"applicantName\":"
        + (name == null ? "null" : "\"" + name + "\"")
        + ",\"applicantPhone\":"
        + (phone == null ? "null" : "\"" + phone + "\"")
        + ",\"officialSourceNote\":\"공식 사이트에서 직접 확인\",\"fieldCheckNote\":\"현장에서 신분증과 대표 권한 확인\"}";
  }

  private String readyBody() {
    return checkBody("PROCEED", "MATCHED", "OPERATING", true, REP_NAME, REP_PHONE);
  }

  private long recordReady(long registrationId) throws Exception {
    String body =
        post(
                "/api/ops/office-registrations/" + registrationId + "/onsite-check",
                readyBody(),
                recorderSession)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.outcome").value("READY"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return Long.parseLong(body.replaceAll("(?s).*\"checkId\":(\\d+).*", "$1"));
  }

  private String approveBody(long checkId) {
    return "{\"basis\":\"ONSITE_VISIT\",\"onsiteCheckId\":"
        + checkId
        + ",\"checks\":{\"licenseNumberVerified\":true,\"businessStatusVerified\":true,"
        + "\"representativeAuthorityVerified\":true,\"identityVerified\":true},"
        + "\"officialSourceNote\":\"공식 사이트에서 직접 확인\"}";
  }

  private ResultActions approveOnsite(long registrationId, long checkId, Cookie cookie)
      throws Exception {
    return post(
        "/api/ops/office-registrations/" + registrationId + "/approve-onsite",
        approveBody(checkId),
        cookie);
  }

  private long count(String sql, Object... args) {
    return jdbcTemplate.queryForObject(sql, Long.class, args);
  }

  @Test
  void 현장_승인_엔드포인트는_로그인이_없으면_401이고_심사_역할이_없으면_403이다() throws Exception {
    Cookie support = operatorSession(createOperator("8101009", "지원", OperatorRole.SUPPORT));
    long id = registration(applicant().getId(), "DRAFT");
    List<String> urls =
        List.of(
            "/api/ops/office-registrations/" + id + "/onsite-check",
            "/api/ops/office-registrations/" + id + "/approve-onsite",
            "/api/ops/office-onsite-designations",
            "/api/ops/office-onsite-designations/1/approve",
            "/api/ops/office-onsite-designations/1/revoke");
    for (String url : urls) {
      assertError(post(url, "{}", null), ErrorCode.UNAUTHENTICATED);
      assertError(post(url, "{}", support), ErrorCode.FORBIDDEN);
    }
    assertError(
        mockMvc.perform(get("/api/ops/office-onsite-designations")), ErrorCode.UNAUTHENTICATED);
    assertError(
        mockMvc.perform(get("/api/ops/office-onsite-designations").cookie(support)),
        ErrorCode.FORBIDDEN);
  }

  @Test
  void 일반_회원_세션으로는_현장_승인을_호출할_수_없고_아무것도_만들지_않는다() throws Exception {
    AppUser user = applicant();
    long id = registration(user.getId(), "DRAFT");
    Cookie member =
        sessions.cookie(
            sessions.createMemberSession(
                new StaffPrincipal(user.getId(), null, null, user.getName(), null),
                Instant.now(),
                Instant.now()));

    post("/api/ops/office-registrations/" + id + "/approve-onsite", approveBody(1), member)
        .andExpect(status().is4xxClientError());
    post("/api/ops/office-registrations/" + id + "/onsite-check", readyBody(), member)
        .andExpect(status().is4xxClientError());
    post("/api/ops/office-onsite-designations", "{}", member)
        .andExpect(status().is4xxClientError());

    assertThat(count("SELECT count(*) FROM office")).isZero();
    assertThat(registrationRow(id)).containsEntry("status", "DRAFT");
  }

  @Test
  void 지정_승인_회수_기록_승인은_재인증이_없으면_STEP_UP_REQUIRED이고_제안만_재인증이_필요_없다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    long designation = designate(id);
    expireStepUp(recorderSession);
    expireStepUp(approverSession);

    proposeFor(registration(applicant().getId(), "DRAFT"), recorderSession)
        .andExpect(status().isCreated());
    assertError(
        post(
            "/api/ops/office-onsite-designations/" + designation + "/approve", "", recorderSession),
        ErrorCode.STEP_UP_REQUIRED);
    assertError(
        post(
            "/api/ops/office-onsite-designations/" + designation + "/revoke",
            "{\"reason\":\"사유\"}",
            recorderSession),
        ErrorCode.STEP_UP_REQUIRED);
    assertError(
        post("/api/ops/office-registrations/" + id + "/onsite-check", readyBody(), recorderSession),
        ErrorCode.STEP_UP_REQUIRED);
    assertError(approveOnsite(id, 1, approverSession), ErrorCode.STEP_UP_REQUIRED);
    assertThat(registrationRow(id)).containsEntry("status", "DRAFT");
  }

  @Test
  void 지정은_제안자와_다른_운영자만_승인하고_같은_대상의_중복_지정은_막는다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    String body =
        proposeFor(id, recorderSession)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PROPOSED"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    long designation = Long.parseLong(body.replaceAll("(?s).*\"designationId\":(\\d+).*", "$1"));

    assertError(proposeFor(id, approverSession), ErrorCode.INVALID_TRANSITION);
    assertError(
        post(
            "/api/ops/office-onsite-designations/" + designation + "/approve", "", recorderSession),
        ErrorCode.SELF_APPROVAL_FORBIDDEN);
    post("/api/ops/office-onsite-designations/" + designation + "/approve", "", approverSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"))
        .andExpect(jsonPath("$.approvedByName").value("승인자"));
    assertError(
        post("/api/ops/office-onsite-designations/" + designation + "/approve", "", thirdSession),
        ErrorCode.INVALID_TRANSITION);
    mockMvc
        .perform(get("/api/ops/office-onsite-designations?status=APPROVED").cookie(approverSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].designationId").value(designation));
    assertThat(
            count(
                "SELECT count(*) FROM ops_audit_log WHERE action_type IN"
                    + " ('OFFICE_ONSITE_DESIGNATION_PROPOSED', 'OFFICE_ONSITE_DESIGNATION_APPROVED')"))
        .isEqualTo(2L);
  }

  @Test
  void 이미_사무소가_있는_대상은_지정할_수_없다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    Map<String, Object> row = registrationRow(id);
    jdbcTemplate.update(
        "INSERT INTO office (name, entity_type, registration_authority,"
            + " real_estate_license_number, business_registration_number, representative_name,"
            + " representative_phone, address) VALUES ('기존', 'INDIVIDUAL', '서울특별시 종로구', ?, ?,"
            + " '김', '02', '서울')",
        row.get("real_estate_license_number"),
        "9999999999");

    assertError(proposeFor(id, recorderSession), ErrorCode.OFFICE_ALREADY_EXISTS);
    assertThat(count("SELECT count(*) FROM office_onsite_designation")).isZero();
  }

  @Test
  void 지정이_없는_일반_신청은_현장_확인도_현장_승인도_받을_수_없다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");

    assertError(
        post("/api/ops/office-registrations/" + id + "/onsite-check", readyBody(), recorderSession),
        ErrorCode.FORBIDDEN);
    assertError(approveOnsite(id, 1, approverSession), ErrorCode.INVALID_TRANSITION);
    assertThat(count("SELECT count(*) FROM office_registration_onsite_check")).isZero();
    assertThat(count("SELECT count(*) FROM office")).isZero();
    assertThat(registrationRow(id)).containsEntry("status", "DRAFT");
  }

  @Test
  void 제안만_됐거나_회수된_지정으로는_현장_확인을_기록할_수_없다() throws Exception {
    long proposedOnly = registration(applicant().getId(), "DRAFT");
    proposeFor(proposedOnly, recorderSession).andExpect(status().isCreated());
    assertError(
        post(
            "/api/ops/office-registrations/" + proposedOnly + "/onsite-check",
            readyBody(),
            recorderSession),
        ErrorCode.FORBIDDEN);

    long revoked = registration(applicant().getId(), "DRAFT");
    long designation = designate(revoked);
    post(
            "/api/ops/office-onsite-designations/" + designation + "/revoke",
            "{\"reason\":\"잘못 지정\"}",
            approverSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("REVOKED"));
    assertError(
        post(
            "/api/ops/office-registrations/" + revoked + "/onsite-check",
            readyBody(),
            recorderSession),
        ErrorCode.FORBIDDEN);
  }

  @Test
  void 지정된_신청은_기록자와_다른_운영자가_증빙_없이_승인하면_사무소와_대표_소속이_만들어진다() throws Exception {
    AppUser user = applicant();
    Cookie applicantSession =
        sessions.cookie(
            sessions.createMemberSession(
                new StaffPrincipal(user.getId(), null, null, user.getName(), null),
                Instant.now(),
                Instant.now()));
    long id = registration(user.getId(), "DRAFT");
    long designation = designate(id);
    long checkId = recordReady(id);
    mockMvc
        .perform(get("/api/offices/current").cookie(applicantSession))
        .andExpect(status().isForbidden());

    approveOnsite(id, checkId, approverSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"))
        .andExpect(jsonPath("$.officeId").isNumber());

    long officeId = count("SELECT id FROM office");
    assertThat(registrationRow(id))
        .containsEntry("status", "APPROVED")
        .containsEntry("resulting_office_id", officeId)
        .containsEntry("supplement_reason", null)
        .containsEntry("supplement_due_at", null);
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT role, status, request_source, user_id FROM office_membership"))
        .containsEntry("role", "OWNER")
        .containsEntry("status", "APPROVED")
        .containsEntry("request_source", "REGISTRATION")
        .containsEntry("user_id", user.getId());
    assertThat(count("SELECT count(*) FROM subscription WHERE office_id = ?", officeId))
        .isEqualTo(1L);
    assertThat(
            count(
                "SELECT count(*) FROM office_registration_status_history WHERE registration_id = ?"
                    + " AND from_status = 'DRAFT' AND to_status = 'APPROVED' AND changed_by_type"
                    + " = 'OPERATOR' AND changed_by_operator_id = ?",
                id,
                approver.id()))
        .isEqualTo(1L);
    var approval = jdbcTemplate.queryForMap("SELECT * FROM office_registration_onsite_approval");
    assertThat(approval)
        .containsEntry("registration_id", id)
        .containsEntry("check_id", checkId)
        .containsEntry("designation_id", designation)
        .containsEntry("office_id", officeId)
        .containsEntry("recorded_by_operator_id", recorder.id())
        .containsEntry("approved_by_operator_id", approver.id())
        .containsEntry("basis", "ONSITE_VISIT")
        .containsEntry("result", "APPROVED");
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT status, consumed_registration_id FROM office_onsite_designation WHERE id"
                    + " = ?",
                designation))
        .containsEntry("status", "CONSUMED")
        .containsEntry("consumed_registration_id", id);
    for (String action :
        List.of(
            "OFFICE_ONSITE_DESIGNATION_PROPOSED",
            "OFFICE_ONSITE_DESIGNATION_APPROVED",
            "OFFICE_REGISTRATION_ONSITE_CHECK_RECORDED",
            "OFFICE_REGISTRATION_ONSITE_APPROVED")) {
      assertThat(count("SELECT count(*) FROM ops_audit_log WHERE action_type = ?", action))
          .as(action)
          .isEqualTo(1L);
    }
    assertThat(
            count(
                "SELECT count(*) FROM ops_audit_log WHERE action_type = 'OFFICE_REGISTRATION_APPROVED'"))
        .isZero();
    mockMvc
        .perform(get("/api/offices/current").cookie(applicantSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("사이로공인중개사"));
    mockMvc
        .perform(get("/api/ops/office-registrations/" + id).cookie(recorderSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"))
        .andExpect(jsonPath("$.onsiteApproval.verifiedByName").value("승인자"))
        .andExpect(jsonPath("$.onsiteApproval.recordedByName").value("기록자"))
        .andExpect(jsonPath("$.onsiteApproval.basis").value("ONSITE_VISIT"))
        .andExpect(jsonPath("$.onsiteCheck.outcome").value("READY"))
        .andExpect(jsonPath("$.onsiteDesignation.status").value("CONSUMED"));
  }

  @Test
  void 제출된_심사_중_신청도_지정되어_있으면_현장_승인할_수_있다() throws Exception {
    long id = registration(applicant().getId(), "PENDING_REVIEW");
    designate(id);
    long checkId = recordReady(id);

    approveOnsite(id, checkId, approverSession).andExpect(status().isOk());

    assertThat(registrationRow(id)).containsEntry("status", "APPROVED");
  }

  @Test
  void 기록자가_자기_기록을_승인할_수_없고_상태는_그대로다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    designate(id);
    long checkId = recordReady(id);

    assertError(approveOnsite(id, checkId, recorderSession), ErrorCode.SELF_APPROVAL_FORBIDDEN);

    assertThat(registrationRow(id)).containsEntry("status", "DRAFT");
    assertThat(count("SELECT count(*) FROM office")).isZero();
    assertThat(count("SELECT count(*) FROM office_registration_onsite_approval")).isZero();
  }

  @Test
  void 데이터베이스도_기록자와_승인자가_같은_승인_행과_다른_신청의_기록을_쓴_승인_행을_거부한다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    long designation = designate(id);
    long checkId = recordReady(id);
    long otherId = registration(applicant().getId(), "DRAFT");
    jdbcTemplate.update(
        "INSERT INTO office (name, entity_type, registration_authority,"
            + " real_estate_license_number, business_registration_number, representative_name,"
            + " representative_phone, address) VALUES ('기존', 'INDIVIDUAL', '서울특별시 종로구', 'DB-1',"
            + " '9999999991', '김', '02', '서울')");
    long officeId = count("SELECT id FROM office");
    String insert =
        "INSERT INTO office_registration_onsite_approval (registration_id, check_id,"
            + " designation_id, office_id, recorded_by_operator_id, approved_by_operator_id,"
            + " approved_at, basis, result, license_number_verified, business_status_verified,"
            + " representative_authority_verified, identity_verified, official_source_note)"
            + " VALUES (?, ?, ?, ?, ?, ?, now(), 'ONSITE_VISIT', 'APPROVED', true, true, true,"
            + " true, '근거')";

    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    insert, id, checkId, designation, officeId, recorder.id(), recorder.id()))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    insert, otherId, checkId, designation, officeId, recorder.id(), approver.id()))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    insert, id, checkId, designation, officeId, approver.id(), recorder.id()))
        .isInstanceOf(DataAccessException.class);
    assertThat(count("SELECT count(*) FROM office_registration_onsite_approval")).isZero();
  }

  @Test
  void 다른_신청의_기록_번호로는_승인할_수_없다() throws Exception {
    long first = registration(applicant().getId(), "DRAFT");
    designate(first);
    long firstCheck = recordReady(first);
    long second = registration(applicant().getId(), "DRAFT");
    designate(second);
    recordReady(second);

    assertError(approveOnsite(second, firstCheck, approverSession), ErrorCode.INVALID_TRANSITION);

    assertThat(registrationRow(second)).containsEntry("status", "DRAFT");
    assertThat(count("SELECT count(*) FROM office")).isZero();
  }

  @Test
  void 기록이_최신이_아니면_승인할_수_없고_최신_기록으로만_승인할_수_있다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    designate(id);
    long stale = recordReady(id);
    long latest = recordReady(id);

    assertError(approveOnsite(id, stale, approverSession), ErrorCode.INVALID_TRANSITION);
    approveOnsite(id, latest, approverSession).andExpect(status().isOk());
  }

  @Test
  void 신청자_대조가_어긋나거나_공식_조회가_일치가_아니면_기록이_거부되고_저장되지_않는다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    designate(id);
    String path = "/api/ops/office-registrations/" + id + "/onsite-check";

    post(
            path,
            checkBody("PROCEED", "MATCHED", "OPERATING", true, "박다른", REP_PHONE),
            recorderSession)
        .andExpect(status().isBadRequest());
    post(
            path,
            checkBody("PROCEED", "MATCHED", "OPERATING", true, REP_NAME, "010-9999-9999"),
            recorderSession)
        .andExpect(status().isBadRequest());
    post(
            path,
            checkBody("PROCEED", "NOT_REFLECTED", "OPERATING", true, REP_NAME, REP_PHONE),
            recorderSession)
        .andExpect(status().isBadRequest());
    post(
            path,
            checkBody("PROCEED", "MATCHED", "CLOSED", true, REP_NAME, REP_PHONE),
            recorderSession)
        .andExpect(status().isBadRequest());
    post(
            path,
            checkBody("PROCEED", "MATCHED", "OPERATING", false, REP_NAME, REP_PHONE),
            recorderSession)
        .andExpect(status().isBadRequest());

    assertThat(count("SELECT count(*) FROM office_registration_onsite_check")).isZero();
  }

  @Test
  void 공식_자료가_아직_반영되지_않아_보류한_기록으로는_승인할_수_없고_새_기록으로_다시_진행할_수_있다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    designate(id);
    String path = "/api/ops/office-registrations/" + id + "/onsite-check";
    String hold =
        post(
                path,
                checkBody("HOLD", "NOT_REFLECTED", "UNKNOWN", false, null, null),
                recorderSession)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.outcome").value("ON_HOLD"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    long holdId = Long.parseLong(hold.replaceAll("(?s).*\"checkId\":(\\d+).*", "$1"));

    assertError(approveOnsite(id, holdId, approverSession), ErrorCode.INVALID_TRANSITION);
    long ready = recordReady(id);
    approveOnsite(id, ready, approverSession).andExpect(status().isOk());
  }

  @Test
  void 일반_증빙_심사로_전환하면_더_이상_현장_경로로_진행할_수_없다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    designate(id);
    String path = "/api/ops/office-registrations/" + id + "/onsite-check";
    post(
            path,
            checkBody("SWITCH_TO_EVIDENCE", "MISMATCH", "UNKNOWN", false, null, null),
            recorderSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.outcome").value("SWITCHED_TO_EVIDENCE"));

    assertError(post(path, readyBody(), recorderSession), ErrorCode.INVALID_TRANSITION);
    assertThat(count("SELECT count(*) FROM office_registration_onsite_check")).isEqualTo(1L);
  }

  @Test
  void 기록_뒤_신청_사실이_바뀌면_승인이_무효가_된다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    designate(id);
    long checkId = recordReady(id);
    jdbcTemplate.update(
        "UPDATE office_registration SET requested_representative_name = '박다른' WHERE id = ?", id);

    assertError(approveOnsite(id, checkId, approverSession), ErrorCode.APPROVAL_INVALIDATED);
    assertThat(registrationRow(id)).containsEntry("status", "DRAFT");
  }

  @Test
  void 기록자가_비활성이_되면_승인이_무효가_된다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    designate(id);
    long checkId = recordReady(id);
    jdbcTemplate.update(
        "UPDATE operator_account SET status = 'DISABLED' WHERE id = ?", recorder.id());

    assertError(approveOnsite(id, checkId, approverSession), ErrorCode.APPROVAL_INVALIDATED);
    assertThat(registrationRow(id)).containsEntry("status", "DRAFT");
  }

  @Test
  void 기록이_72시간이_지나면_승인이_무효가_된다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    designate(id);
    long checkId = recordReady(id);
    jdbcTemplate.execute("ALTER TABLE office_registration_onsite_check DISABLE TRIGGER USER");
    try {
      jdbcTemplate.update(
          "UPDATE office_registration_onsite_check SET recorded_at = now() - interval '73 hours'"
              + " WHERE id = ?",
          checkId);
    } finally {
      jdbcTemplate.execute("ALTER TABLE office_registration_onsite_check ENABLE TRIGGER USER");
    }

    assertError(approveOnsite(id, checkId, approverSession), ErrorCode.APPROVAL_INVALIDATED);
  }

  @Test
  void 같은_개설등록번호의_사무소가_이미_있으면_409이고_승인_기록도_지정_소진도_남지_않는다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    long designation = designate(id);
    long checkId = recordReady(id);
    jdbcTemplate.update(
        "INSERT INTO office (name, entity_type, registration_authority,"
            + " real_estate_license_number, business_registration_number, representative_name,"
            + " representative_phone, address) VALUES ('기존', 'INDIVIDUAL', '서울특별시 종로구', ?,"
            + " '9999999992', '김', '02', '서울')",
        registrationRow(id).get("real_estate_license_number"));

    assertError(approveOnsite(id, checkId, approverSession), ErrorCode.OFFICE_ALREADY_EXISTS);

    assertThat(registrationRow(id)).containsEntry("status", "DRAFT");
    assertThat(count("SELECT count(*) FROM office_registration_onsite_approval")).isZero();
    assertThat(count("SELECT count(*) FROM office_membership")).isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_onsite_designation WHERE id = ?",
                String.class,
                designation))
        .isEqualTo("APPROVED");
  }

  @Test
  void 동시에_두_운영자가_승인하면_하나만_성공하고_사무소는_하나다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    designate(id);
    long checkId = recordReady(id);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var tasks =
          List.of(
              pool.submit(
                  () ->
                      approveOnsite(id, checkId, approverSession)
                          .andReturn()
                          .getResponse()
                          .getStatus()),
              pool.submit(
                  () ->
                      approveOnsite(id, checkId, thirdSession)
                          .andReturn()
                          .getResponse()
                          .getStatus()));
      assertThat(List.of(tasks.get(0).get(), tasks.get(1).get()))
          .containsExactlyInAnyOrder(200, 409);
    } finally {
      pool.shutdownNow();
    }
    assertThat(count("SELECT count(*) FROM office")).isEqualTo(1L);
    assertThat(count("SELECT count(*) FROM office_registration_onsite_approval")).isEqualTo(1L);
    assertThat(count("SELECT count(*) FROM office_membership")).isEqualTo(1L);
  }

  @Test
  void 이미_승인된_신청은_다시_승인할_수_없다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    designate(id);
    long checkId = recordReady(id);
    approveOnsite(id, checkId, approverSession).andExpect(status().isOk());

    assertError(approveOnsite(id, checkId, thirdSession), ErrorCode.INVALID_TRANSITION);
    assertThat(count("SELECT count(*) FROM office")).isEqualTo(1L);
  }

  @Test
  void 확인_기록과_승인_기록은_고치거나_지울_수_없고_지정은_지울_수_없다() throws Exception {
    long id = registration(applicant().getId(), "DRAFT");
    long designation = designate(id);
    long checkId = recordReady(id);
    approveOnsite(id, checkId, approverSession).andExpect(status().isOk());

    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE office_registration_onsite_check SET field_check_note = 'x' WHERE id = ?",
                    checkId))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM office_registration_onsite_check"))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(
            () -> jdbcTemplate.update("UPDATE office_registration_onsite_approval SET memo = 'x'"))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM office_registration_onsite_approval"))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM office_onsite_designation"))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE office_onsite_designation SET real_estate_license_number = 'X' WHERE"
                        + " id = ?",
                    designation))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE office_onsite_designation SET status = 'APPROVED' WHERE id = ?",
                    designation))
        .isInstanceOf(DataAccessException.class);
  }

  @Test
  void 일반_증빙_승인은_그대로_동작하고_현장_승인_기록을_만들지_않는다() throws Exception {
    long id = registration(applicant().getId(), "PENDING_REVIEW");
    long revisionId =
        jdbcTemplate.queryForObject(
            "INSERT INTO office_registration_revision (registration_id, revision_no,"
                + " requested_office_name, requested_address) VALUES (?, 1, '사이로공인중개사',"
                + " '서울 종로구 1') RETURNING id",
            Long.class,
            id);
    for (String type :
        new String[] {
          "BROKERAGE_LICENSE", "BUSINESS_CERTIFICATE", "REPRESENTATIVE_QUALIFICATION"
        }) {
      jdbcTemplate.update(
          "INSERT INTO office_registration_evidence (revision_id, evidence_type, object_key)"
              + " VALUES (?, ?, ?)",
          revisionId,
          type,
          "test/" + id + "/" + type + ".pdf");
    }
    String items =
        "{\"items\":["
            + String.join(
                ",",
                List.of(
                        "REVISION_MATCH",
                        "SOURCE_VERIFIED",
                        "REGISTRATION_RELATION",
                        "QUALIFICATION_EDUCATION",
                        "EMPLOYMENT_ROSTER")
                    .stream()
                    .map(code -> "{\"itemCode\":\"" + code + "\",\"checked\":true}")
                    .toList())
            + "]}";
    mockMvc
        .perform(
            com.sairo.be.support.AuthFlowSupport.withCsrf(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                        "/api/ops/office-registrations/" + id + "/checklist")
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content(items)
                    .cookie(recorderSession)))
        .andExpect(status().isOk());

    post("/api/ops/office-registrations/" + id + "/approve", "", approverSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));

    assertThat(count("SELECT count(*) FROM office_registration_onsite_approval")).isZero();
    assertThat(
            count(
                "SELECT count(*) FROM ops_audit_log WHERE action_type ="
                    + " 'OFFICE_REGISTRATION_APPROVED'"))
        .isEqualTo(1L);
  }
}
