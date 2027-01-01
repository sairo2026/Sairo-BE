package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.service.ScheduleLockKeys;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.LockProbe;
import com.sairo.be.support.VisitOutcomeTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ApplyGrantIntegrationTest extends VisitOutcomeTestBase {

  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private AdvisoryLock advisoryLock;

  @BeforeEach
  void resetRateLimits() {
    jdbcTemplate.update("DELETE FROM rate_limit_counter");
  }

  private record Grantee(TestData.Staff staff, Cookie cookie) {

    long officeId() {
      return staff.office().getId();
    }

    long membershipId() {
      return staff.membership().getId();
    }
  }

  private record Granted(RequestFixture owner, Grantee grantee, long grantId) {}

  private record CrossRequest(Granted granted, long coordinationId, long requestId) {}

  private static String grantsUrl(RequestFixture f) {
    return "/api/properties/"
        + f.propertyId()
        + "/access-approvals/"
        + f.approvalId()
        + "/apply-grants";
  }

  private Grantee grantee() {
    TestData.Staff staff = newStaff(OfficeMembershipRole.OWNER);
    verify(staff);
    return new Grantee(staff, cookieOf(staff));
  }

  private void verify(TestData.Staff staff) {
    jdbcTemplate.update(
        "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " requested_office_name, requested_representative_name,"
            + " requested_representative_phone, requested_address, applicant_registration_relation,"
            + " resulting_office_id, reviewed_at) VALUES (?, 'APPROVED', 'INDIVIDUAL', '서울', ?,"
            + " '1234567890', '사무소', '홍대표', '010-0000-0000', '서울', '대표', ?, now())",
        staff.user().getId(),
        "LIC-" + System.nanoTime(),
        staff.office().getId());
  }

  private JsonNode grant(RequestFixture f, String body) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(jsonPostAs(grantsUrl(f), body, f.cookie()))
            .andExpect(status().isCreated())
            .andReturn());
  }

  private Granted granted() throws Exception {
    RequestFixture owner = requestFixture();
    Grantee grantee = grantee();
    long grantId =
        grant(owner, "{\"granteeOfficeId\":" + grantee.officeId() + "}").get("grantId").longValue();
    return new Granted(owner, grantee, grantId);
  }

  private CrossRequest crossRequest() throws Exception {
    Granted g = granted();
    long customer = insertCustomer(g.grantee().officeId(), g.grantee().membershipId(), "박수요");
    long coordinationId =
        createCoordination(
                g.grantee().cookie(),
                customer,
                null,
                today(),
                today().plusDays(10),
                g.owner().propertyId())
            .get("coordinationId")
            .longValue();
    long candidateId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM visit_candidate_property WHERE coordination_id = ?",
            Long.class,
            coordinationId);
    submitCustomerSlots(g.grantee().cookie(), coordinationId, visitDay(), 10, 16);
    setCoordinationStatus(coordinationId, "FINAL_CONFIRMATION_REQUIRED");
    long requestId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            requestUrl(coordinationId),
                            requestBody(candidateId, visitDay(), "10:00", "10:30"),
                            g.grantee().cookie()))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.crossOffice").value(true))
                    .andExpect(jsonPath("$.accessGrantId").value(g.grantId()))
                    .andReturn())
            .get("requestId")
            .longValue();
    return new CrossRequest(g, coordinationId, requestId);
  }

  @Test
  void 대표_출입승인에_다른_사무소_허용을_부여하고_목록으로_본다() throws Exception {
    RequestFixture owner = requestFixture();
    Grantee grantee = grantee();

    mockMvc
        .perform(
            jsonPostAs(
                grantsUrl(owner),
                "{\"granteeOfficeId\":" + grantee.officeId() + "}",
                owner.cookie()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.approvalId").value(owner.approvalId()))
        .andExpect(jsonPath("$.propertyId").value(owner.propertyId()))
        .andExpect(jsonPath("$.ownerOfficeId").value(owner.owner().office().getId()))
        .andExpect(jsonPath("$.granteeOfficeId").value(grantee.officeId()))
        .andExpect(jsonPath("$.scope").value("OFFICE"))
        .andExpect(jsonPath("$.granteeMembershipId").doesNotExist())
        .andExpect(jsonPath("$.grantedByMembershipId").value(owner.owner().membership().getId()))
        .andExpect(jsonPath("$.state").value("ACTIVE"))
        .andExpect(jsonPath("$.openRequestCount").value(0));

    mockMvc
        .perform(authedGet(grantsUrl(owner), owner.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].state").value("ACTIVE"));
    mockMvc
        .perform(authedGet(grantsUrl(owner) + "?state=REVOKED", owner.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));
    assertThat(
            count(
                "SELECT count(*) FROM visit_property_apply_grant_event WHERE event_type ="
                    + " 'GRANTED' AND source = 'OFFICE'"))
        .isEqualTo(1);
  }

  @Test
  void 중개사_허용_응답과_목록은_허용받은_중개사_이름을_첫_글자만_남기고_가린다() throws Exception {
    RequestFixture owner = requestFixture();
    Grantee grantee = grantee();
    String fullName = grantee.staff().user().getName();
    String masked = fullName.substring(0, 1) + "*".repeat(fullName.length() - 1);
    assertThat(masked).isNotEqualTo(fullName);

    mockMvc
        .perform(
            jsonPostAs(
                grantsUrl(owner),
                "{\"granteeOfficeId\":"
                    + grantee.officeId()
                    + ",\"granteeMembershipId\":"
                    + grantee.membershipId()
                    + "}",
                owner.cookie()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.scope").value("MEMBER"))
        .andExpect(jsonPath("$.granteeMembershipId").value(grantee.membershipId()))
        .andExpect(jsonPath("$.granteeMemberName").value(masked));
    mockMvc
        .perform(authedGet(grantsUrl(owner), owner.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].granteeMemberName").value(masked));
  }

  @Test
  void 탈퇴한_구성원_접두사로_시작하는_실명을_가진_활성_중개사도_이름을_가린다() throws Exception {
    RequestFixture owner = requestFixture();
    Grantee grantee = grantee();
    jdbcTemplate.update(
        "UPDATE app_user SET name = ? WHERE id = ?", "탈퇴한 구성원 김민수", grantee.staff().user().getId());

    mockMvc
        .perform(
            jsonPostAs(
                grantsUrl(owner),
                "{\"granteeOfficeId\":"
                    + grantee.officeId()
                    + ",\"granteeMembershipId\":"
                    + grantee.membershipId()
                    + "}",
                owner.cookie()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.granteeMemberName").value("탈**********"));
    mockMvc
        .perform(authedGet(grantsUrl(owner), owner.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].granteeMemberName").value("탈**********"));
  }

  @Test
  void 탈퇴_표기와_정확히_같은_이름의_활성_중개사도_이름을_가린다() throws Exception {
    RequestFixture owner = requestFixture();
    Grantee grantee = grantee();
    jdbcTemplate.update(
        "UPDATE app_user SET name = ? WHERE id = ?", "탈퇴한 구성원", grantee.staff().user().getId());

    mockMvc
        .perform(
            jsonPostAs(
                grantsUrl(owner),
                "{\"granteeOfficeId\":"
                    + grantee.officeId()
                    + ",\"granteeMembershipId\":"
                    + grantee.membershipId()
                    + "}",
                owner.cookie()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.granteeMemberName").value("탈******"));
    mockMvc
        .perform(authedGet(grantsUrl(owner), owner.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].granteeMemberName").value("탈******"));
  }

  @Test
  void 허용_부여_호출이_사무소_분당_한도를_넘으면_429이고_다른_사무소는_영향받지_않는다() throws Exception {
    RequestFixture owner = requestFixture();
    Grantee grantee = grantee();
    String selfTarget = "{\"granteeOfficeId\":" + owner.owner().office().getId() + "}";
    List<Cookie> callers = new ArrayList<>();
    callers.add(owner.cookie());
    for (int i = 0; i < 3; i++) {
      callers.add(cookieOf(staffIn(owner.owner().office(), OfficeMembershipRole.AGENT)));
    }

    for (Cookie caller : callers) {
      for (int i = 0; i < 15; i++) {
        mockMvc
            .perform(jsonPostAs(grantsUrl(owner), selfTarget, caller))
            .andExpect(status().is(org.hamcrest.Matchers.not(429)));
      }
    }
    assertError(
        mockMvc.perform(jsonPostAs(grantsUrl(owner), selfTarget, owner.cookie())),
        ErrorCode.RATE_LIMITED);
    assertError(
        mockMvc.perform(jsonPostAs(grantsUrl(owner), selfTarget, callers.get(1))),
        ErrorCode.RATE_LIMITED);

    RequestFixture another = requestFixture();
    mockMvc
        .perform(
            jsonPostAs(
                grantsUrl(another),
                "{\"granteeOfficeId\":" + grantee.officeId() + "}",
                another.cookie()))
        .andExpect(status().isCreated());
  }

  @Test
  void 허용_부여_호출이_사용자_분당_한도를_넘으면_429이고_다른_사용자는_영향받지_않는다() throws Exception {
    RequestFixture owner = requestFixture();
    Grantee grantee = grantee();
    String selfTarget = "{\"granteeOfficeId\":" + owner.owner().office().getId() + "}";

    for (int i = 0; i < 20; i++) {
      assertError(
          mockMvc.perform(jsonPostAs(grantsUrl(owner), selfTarget, owner.cookie())),
          ErrorCode.APPLY_GRANT_TARGET_INVALID);
    }
    assertError(
        mockMvc.perform(jsonPostAs(grantsUrl(owner), selfTarget, owner.cookie())),
        ErrorCode.RATE_LIMITED);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                grantsUrl(owner),
                "{\"granteeOfficeId\":" + grantee.officeId() + "}",
                owner.cookie())),
        ErrorCode.RATE_LIMITED);

    RequestFixture another = requestFixture();
    mockMvc
        .perform(
            jsonPostAs(
                grantsUrl(another),
                "{\"granteeOfficeId\":" + grantee.officeId() + "}",
                another.cookie()))
        .andExpect(status().isCreated());
  }

  @Test
  void 시험_분류가_커밋되는_동안_들어온_허용_부여는_기다린_뒤_거절한다() throws Exception {
    RequestFixture owner = requestFixture();
    Grantee grantee = grantee();
    long operator = new BillingFixtures(jdbcTemplate).creatorOperator();
    var pool = Executors.newSingleThreadExecutor();
    try {
      var creation =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    jdbcTemplate.update(
                        "INSERT INTO billing_internal_test_office_event (office_id, action,"
                            + " operator_id, reason) VALUES (?, 'CLASSIFY', ?, '시험')",
                        grantee.officeId(),
                        operator);
                    var submitted =
                        pool.submit(
                            () ->
                                mockMvc.perform(
                                    jsonPostAs(
                                        grantsUrl(owner),
                                        "{\"granteeOfficeId\":" + grantee.officeId() + "}",
                                        owner.cookie())));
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
                    return submitted;
                  });
      assertError(creation.get(60, TimeUnit.SECONDS), ErrorCode.APPLY_GRANT_TARGET_INVALID);
    } finally {
      pool.shutdownNow();
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM visit_property_apply_grant WHERE grantee_office_id = ?",
                Long.class,
                grantee.officeId()))
        .isZero();
  }

  @Test
  void 업무_쓰기_제한_사무소의_허용_부여는_403이다() throws Exception {
    RequestFixture owner = requestFixture();
    Grantee grantee = grantee();
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status, past_due_since)"
            + " VALUES (?, 'SOLO', 'PAST_DUE_RESTRICTED', now() - interval '9 days')",
        owner.owner().office().getId());

    assertError(
        mockMvc.perform(
            jsonPostAs(
                grantsUrl(owner),
                "{\"granteeOfficeId\":" + grantee.officeId() + "}",
                owner.cookie())),
        ErrorCode.OFFICE_WRITE_RESTRICTED);
  }

  @Test
  void 같은_대상의_활성_허용이_있으면_409이고_사무소_전체_허용은_중개사_허용을_막는다() throws Exception {
    Granted g = granted();

    assertError(
        mockMvc.perform(
            jsonPostAs(
                grantsUrl(g.owner()),
                "{\"granteeOfficeId\":" + g.grantee().officeId() + "}",
                g.owner().cookie())),
        ErrorCode.APPLY_GRANT_DUPLICATE_ACTIVE);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                grantsUrl(g.owner()),
                "{\"granteeOfficeId\":"
                    + g.grantee().officeId()
                    + ",\"granteeMembershipId\":"
                    + g.grantee().membershipId()
                    + "}",
                g.owner().cookie())),
        ErrorCode.APPLY_GRANT_DUPLICATE_ACTIVE);
  }

  @Test
  void 중개사_한_명_허용이_있어도_사무소_전체_허용을_만든다() throws Exception {
    RequestFixture owner = requestFixture();
    Grantee grantee = grantee();
    grant(
            owner,
            "{\"granteeOfficeId\":"
                + grantee.officeId()
                + ",\"granteeMembershipId\":"
                + grantee.membershipId()
                + "}")
        .get("scope");

    mockMvc
        .perform(
            jsonPostAs(
                grantsUrl(owner),
                "{\"granteeOfficeId\":" + grantee.officeId() + "}",
                owner.cookie()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.scope").value("OFFICE"));
  }

  @Test
  void 허용_대상이_잘못되면_422이고_만료_시각이_범위_밖이면_400이다() throws Exception {
    RequestFixture owner = requestFixture();
    TestData.Staff unverified = newStaff(OfficeMembershipRole.OWNER);
    Grantee grantee = grantee();
    TestData.Staff deputy = staffIn(grantee.staff().office(), OfficeMembershipRole.DEPUTY);

    assertError(
        mockMvc.perform(
            jsonPostAs(
                grantsUrl(owner),
                "{\"granteeOfficeId\":" + owner.owner().office().getId() + "}",
                owner.cookie())),
        ErrorCode.APPLY_GRANT_TARGET_INVALID);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                grantsUrl(owner),
                "{\"granteeOfficeId\":" + unverified.office().getId() + "}",
                owner.cookie())),
        ErrorCode.APPLY_GRANT_TARGET_INVALID);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                grantsUrl(owner),
                "{\"granteeOfficeId\":"
                    + grantee.officeId()
                    + ",\"granteeMembershipId\":"
                    + deputy.membership().getId()
                    + "}",
                owner.cookie())),
        ErrorCode.APPLY_GRANT_TARGET_INVALID);
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                grantsUrl(owner),
                "{\"granteeOfficeId\":"
                    + grantee.officeId()
                    + ",\"expiresAt\":\""
                    + today().plusDays(90)
                    + "T00:00:00+09:00\"}",
                owner.cookie())),
        "expiresAt",
        "OUT_OF_RANGE");
  }

  @Test
  void 공동_승인자_출입승인과_철회된_출입승인에는_허용할_수_없다() throws Exception {
    RequestFixture owner = requestFixture();
    Grantee grantee = grantee();
    long coApproval = registerApproval(owner.cookie(), owner.propertyId(), "CO_APPROVER", -1, 30);

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/properties/"
                    + owner.propertyId()
                    + "/access-approvals/"
                    + coApproval
                    + "/apply-grants",
                "{\"granteeOfficeId\":" + grantee.officeId() + "}",
                owner.cookie())),
        ErrorCode.INVALID_TRANSITION);
    jdbcTemplate.update(
        "UPDATE property_access_approval SET revoked_at = now(), revocation_reason = '철회',"
            + " revocation_recorded_at = now(), revoked_by_user_id = ? WHERE id = ?",
        owner.owner().user().getId(),
        owner.approvalId());
    assertError(
        mockMvc.perform(
            jsonPostAs(
                grantsUrl(owner),
                "{\"granteeOfficeId\":" + grantee.officeId() + "}",
                owner.cookie())),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 허용_경로는_로그인_역할_사무소_경계를_검사한다() throws Exception {
    Granted g = granted();
    RequestFixture owner = g.owner();
    Cookie deputy = cookieOf(staffIn(owner.owner().office(), OfficeMembershipRole.DEPUTY));
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String body = "{\"granteeOfficeId\":" + g.grantee().officeId() + "}";
    String revokeUrl = grantsUrl(owner) + "/" + g.grantId() + "/revoke";
    String revokeBody = "{\"reason\":\"회수\"}";

    assertError(
        mockMvc.perform(jsonPostAs(grantsUrl(owner), body, null)), ErrorCode.UNAUTHENTICATED);
    assertError(mockMvc.perform(get(grantsUrl(owner))), ErrorCode.UNAUTHENTICATED);
    assertError(
        mockMvc.perform(jsonPostAs(revokeUrl, revokeBody, null)), ErrorCode.UNAUTHENTICATED);
    assertError(mockMvc.perform(get("/api/apply-grants/received")), ErrorCode.UNAUTHENTICATED);
    assertError(mockMvc.perform(jsonPostAs(grantsUrl(owner), body, deputy)), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(authedGet(grantsUrl(owner), deputy)), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(jsonPostAs(revokeUrl, revokeBody, deputy)), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(authedGet("/api/apply-grants/received", deputy)), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(jsonPostAs(grantsUrl(owner), body, other)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(authedGet(grantsUrl(owner), other)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(jsonPostAs(revokeUrl, revokeBody, other)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                grantsUrl(owner) + "/" + (g.grantId() + 1000) + "/revoke",
                revokeBody,
                owner.cookie())),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 허용받은_사무소는_매물_목록을_보고_후보로_담아_신청한다() throws Exception {
    Granted g = granted();
    Cookie stranger = cookieOf(newStaff(OfficeMembershipRole.OWNER));

    mockMvc
        .perform(authedGet("/api/apply-grants/received", g.grantee().cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].grantId").value(g.grantId()))
        .andExpect(jsonPath("$.items[0].propertyId").value(g.owner().propertyId()))
        .andExpect(jsonPath("$.items[0].scope").value("OFFICE"))
        .andExpect(jsonPath("$.items[0].conditionRegistered").value(true))
        .andExpect(jsonPath("$.items[0].dealTypes").isArray())
        .andExpect(jsonPath("$.items[0].propertyAddressDetail").doesNotExist())
        .andExpect(jsonPath("$.items[0].approverName").doesNotExist());
    mockMvc
        .perform(authedGet("/api/apply-grants/received", stranger))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));

    CrossRequest c = crossRequestFrom(g);
    String propertyName =
        jdbcTemplate.queryForObject(
            "SELECT name FROM property WHERE id = ?", String.class, g.owner().propertyId());
    mockMvc
        .perform(authedGet("/api/visit-coordinations", g.grantee().cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].coordinationId").value(c.coordinationId()))
        .andExpect(jsonPath("$.items[0].candidateProperties[0].propertyName").value(propertyName));
    mockMvc
        .perform(authedGet("/api/visit-coordinations", stranger))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items").isEmpty());
    mockMvc
        .perform(authedGet("/api/visit-coordinations/" + c.coordinationId(), g.grantee().cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.candidateProperties[0].crossOffice").value(true))
        .andExpect(jsonPath("$.candidateProperties[0].grantId").value(g.grantId()))
        .andExpect(jsonPath("$.candidateProperties[0].grantState").value("ACTIVE"))
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddressDetail").doesNotExist());
  }

  @Test
  void 허용이_없는_다른_사무소_매물은_후보로_담을_수_없다() throws Exception {
    RequestFixture owner = requestFixture();
    Grantee grantee = grantee();
    long customer = insertCustomer(grantee.officeId(), grantee.membershipId(), "박수요");

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/visit-coordinations",
                createBody(
                    customer,
                    null,
                    today(),
                    today().plusDays(10),
                    java.util.List.of(owner.propertyId())),
                grantee.cookie())),
        ErrorCode.CANDIDATE_NOT_ALLOWED);
  }

  @Test
  void 회수하면_허용_근거_신청_대기_신청을_만료로_종결하고_다시_회수하면_409이다() throws Exception {
    CrossRequest c = crossRequest();
    Granted g = c.granted();
    String revokeUrl = grantsUrl(g.owner()) + "/" + g.grantId() + "/revoke";

    mockMvc
        .perform(jsonPostAs(revokeUrl, "{\"reason\":\"계약 협의가 끝났다\"}", g.owner().cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.grant.state").value("REVOKED"))
        .andExpect(jsonPath("$.grant.revokeSource").value("OFFICE"))
        .andExpect(jsonPath("$.grant.revokeReason").value("계약 협의가 끝났다"))
        .andExpect(jsonPath("$.closedRequestIds[0]").value(c.requestId()))
        .andExpect(jsonPath("$.keptScheduleItemIds").isEmpty());

    assertThat(requestStatus(c.requestId())).isEqualTo("EXPIRED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT reason FROM visit_request_status_history WHERE request_id = ? AND"
                    + " to_status = 'EXPIRED'",
                String.class,
                c.requestId()))
        .isEqualTo("GRANT_REVOKED");
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_notice WHERE request_id = ? AND notice_type ="
                    + " 'GRANT_REVOKED'",
                c.requestId()))
        .isEqualTo(1);
    assertThat(coordinationStatus(c.coordinationId())).isEqualTo("FINAL_CONFIRMATION_REQUIRED");
    assertThat(
            count(
                "SELECT affected_request_count FROM visit_property_apply_grant_event WHERE"
                    + " grant_id = ? AND event_type = 'REVOKED'",
                g.grantId()))
        .isEqualTo(1);

    assertError(
        mockMvc.perform(jsonPostAs(revokeUrl, "{\"reason\":\"다시\"}", g.owner().cookie())),
        ErrorCode.INVALID_TRANSITION);
    mockMvc
        .perform(authedGet("/api/apply-grants/received", g.grantee().cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));
    mockMvc
        .perform(
            authedGet(
                "/api/properties/" + g.owner().propertyId() + "/cross-office-requests",
                g.owner().cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].requestId").value(c.requestId()))
        .andExpect(jsonPath("$.items[0].status").value("EXPIRED"))
        .andExpect(jsonPath("$.items[0].closeReasonCode").value("GRANT_REVOKED"));
  }

  @Test
  void 출입승인_철회를_접수하면_허용이_만료되고_신청_대기_신청은_GRANT_EXPIRED로_종결한다() throws Exception {
    CrossRequest c = crossRequest();
    RequestFixture owner = c.granted().owner();

    postVersioned(
            "/api/visit-coordinations/" + owner.coordinationId() + "/access-revocations",
            "{\"approvalId\":"
                + owner.approvalId()
                + ",\"revokedAt\":\""
                + minutesAgo(5)
                + "\",\"revocationReason\":\"점유자 요청\"}",
            owner.cookie(),
            coordinationVersion(owner.coordinationId()))
        .andExpect(status().isOk());

    assertThat(requestStatus(c.requestId())).isEqualTo("EXPIRED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT reason FROM visit_request_status_history WHERE request_id = ? AND"
                    + " to_status = 'EXPIRED'",
                String.class,
                c.requestId()))
        .isEqualTo("GRANT_EXPIRED");
    assertThat(
            count(
                "SELECT count(*) FROM visit_property_apply_grant_event WHERE grant_id = ? AND"
                    + " event_type = 'EXPIRED' AND source = 'SYSTEM'",
                c.granted().grantId()))
        .isEqualTo(1);
    mockMvc
        .perform(authedGet(grantsUrl(owner), owner.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].state").value("EXPIRED"))
        .andExpect(jsonPath("$.items[0].revokedAt").doesNotExist());
  }

  private ResultActions createWith(Grantee grantee, long customer, long propertyId)
      throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            "/api/visit-coordinations",
            createBody(customer, null, today(), today().plusDays(10), List.of(propertyId)),
            grantee.cookie()));
  }

  @Test
  void 허용이_없는_다른_사무소의_매물은_잠그지_않고_거절하며_기다리는_사이_회수된_허용도_다시_본다() throws Exception {
    Granted g = granted();
    long property = g.owner().propertyId();
    long customer = insertCustomer(g.grantee().officeId(), g.grantee().membershipId(), "박수요");
    Grantee stranger = grantee();
    long strangerCustomer = insertCustomer(stranger.officeId(), stranger.membershipId(), "최수요");
    LockProbe probe = new LockProbe(jdbcTemplate, transactionManager);

    assertError(
        probe.holding(
            () -> probe.lockRow("property", property),
            () -> createWith(stranger, strangerCustomer, property)),
        ErrorCode.CANDIDATE_NOT_ALLOWED);

    assertError(
        probe.waiting(
            () -> probe.lockRow("property", property),
            () -> createWith(g.grantee(), customer, property),
            () ->
                jdbcTemplate.update(
                    "UPDATE visit_property_apply_grant SET revoked_at = now(), revoke_source ="
                        + " 'SYSTEM', revoke_reason = '회수' WHERE id = ?",
                    g.grantId())),
        ErrorCode.CANDIDATE_NOT_ALLOWED);

    assertThat(
            count(
                "SELECT count(*) FROM visit_coordination WHERE office_id IN (?, ?)",
                g.grantee().officeId(),
                stranger.officeId()))
        .isZero();
  }

  @Test
  void 철회는_기다리는_사이_잠그지_않은_사무소의_신청이_생기면_조율을_잡지_않고_충돌로_응답한다() throws Exception {
    CrossRequest c = crossRequest();
    RequestFixture owner = c.granted().owner();
    long version = coordinationVersion(owner.coordinationId());
    jdbcTemplate.update(
        "UPDATE visit_request SET status = 'WITHDRAWN', closed_at = now() WHERE id = ?",
        c.requestId());
    LockProbe probe = new LockProbe(jdbcTemplate, transactionManager);

    assertError(
            probe.waiting(
                () -> probe.lockRow("property_access_approval", owner.approvalId()),
                () ->
                    postVersioned(
                        coordinationUrl(owner.coordinationId()) + "/access-revocations",
                        "{\"approvalId\":"
                            + owner.approvalId()
                            + ",\"revokedAt\":\""
                            + minutesAgo(1)
                            + "\",\"revocationReason\":\"점유자 요청\"}",
                        owner.cookie(),
                        version),
                () ->
                    jdbcTemplate.update(
                        "UPDATE visit_request SET status = 'PENDING', closed_at = NULL WHERE id ="
                            + " ?",
                        c.requestId())),
            ErrorCode.VERSION_CONFLICT)
        .andExpect(jsonPath("$.currentVersion").doesNotExist());

    assertThat(requestStatus(c.requestId())).isEqualTo("PENDING");
    assertThat(
            count(
                "SELECT count(*) FROM property_access_approval WHERE id = ? AND revoked_at IS NULL",
                owner.approvalId()))
        .isEqualTo(1);
  }

  @Test
  void 보관은_승인을_기다리는_동안_매물과_허용과_조율을_잡지_않는다() throws Exception {
    CrossRequest c = crossRequest();
    RequestFixture owner = c.granted().owner();
    cancel(owner.cookie(), owner.coordinationId(), "{\"reason\":\"매물 거래 종료\"}")
        .andExpect(status().isOk());
    LockProbe probe = new LockProbe(jdbcTemplate, transactionManager);

    probe
        .waiting(
            () -> probe.lockRow("property_access_approval", owner.approvalId()),
            () ->
                mockMvc.perform(deleteAs("/api/properties/" + owner.propertyId(), owner.cookie())),
            () -> {
              probe.requireFree("property", owner.propertyId());
              probe.requireFree("visit_property_apply_grant", c.granted().grantId());
              probe.requireFree("visit_coordination", c.coordinationId());
            })
        .andExpect(status().isNoContent());

    assertThat(requestStatus(c.requestId())).isEqualTo("EXPIRED");
  }

  @Test
  void 매물을_먼저_잡고_허용을_기다리는_옛_서버의_보관과_교착되지_않고_충돌로_응답한다() throws Exception {
    CrossRequest c = crossRequest();
    RequestFixture owner = c.granted().owner();
    cancel(owner.cookie(), owner.coordinationId(), "{\"reason\":\"매물 거래 종료\"}")
        .andExpect(status().isOk());
    LockProbe probe = new LockProbe(jdbcTemplate, transactionManager);

    assertError(
        probe.waiting(
            () -> {
              jdbcTemplate.execute("SET LOCAL deadlock_timeout = '100ms'");
              probe.lockRow("property", owner.propertyId());
            },
            () ->
                mockMvc.perform(deleteAs("/api/properties/" + owner.propertyId(), owner.cookie())),
            () -> probe.lockRow("visit_property_apply_grant", c.granted().grantId())),
        ErrorCode.VERSION_CONFLICT);

    assertThat(requestStatus(c.requestId())).isEqualTo("PENDING");
  }

  @Test
  void 철회는_신청_허용을_기다리는_동안_다른_사무소의_조율을_잡지_않는다() throws Exception {
    CrossRequest c = crossRequest();
    RequestFixture owner = c.granted().owner();
    long version = coordinationVersion(owner.coordinationId());
    LockProbe probe = new LockProbe(jdbcTemplate, transactionManager);

    probe
        .waiting(
            () -> probe.lockRow("visit_property_apply_grant", c.granted().grantId()),
            () ->
                postVersioned(
                    coordinationUrl(owner.coordinationId()) + "/access-revocations",
                    "{\"approvalId\":"
                        + owner.approvalId()
                        + ",\"revokedAt\":\""
                        + minutesAgo(1)
                        + "\",\"revocationReason\":\"점유자 요청\"}",
                    owner.cookie(),
                    version),
            () -> {
              probe.requireFree("visit_coordination", c.coordinationId());
              probe.requireFree("visit_coordination", owner.coordinationId());
            })
        .andExpect(status().isOk());

    assertThat(requestStatus(c.requestId())).isEqualTo("EXPIRED");
  }

  @Test
  void 철회가_다른_사무소_담당자를_기다리는_동안에도_승인과_허용을_근거로_적을_수_있다() throws Exception {
    CrossRequest c = crossRequest();
    RequestFixture owner = c.granted().owner();
    Grantee grantee = c.granted().grantee();
    long version = coordinationVersion(owner.coordinationId());
    LockProbe probe = new LockProbe(jdbcTemplate, transactionManager);

    probe
        .waiting(
            () ->
                advisoryLock.lockForTransaction(
                    ScheduleLockKeys.manager(grantee.officeId(), grantee.membershipId())),
            () ->
                postVersioned(
                    coordinationUrl(owner.coordinationId()) + "/access-revocations",
                    "{\"approvalId\":"
                        + owner.approvalId()
                        + ",\"revokedAt\":\""
                        + minutesAgo(1)
                        + "\",\"revocationReason\":\"점유자 요청\"}",
                    owner.cookie(),
                    version),
            () -> {
              probe.requireReferable("property_access_approval", owner.approvalId());
              probe.requireReferable("visit_property_apply_grant", c.granted().grantId());
            })
        .andExpect(status().isOk());
  }

  @Test
  void 매물을_보관하면_허용을_회수하고_신청_대기_신청을_상태_이력과_알림을_남겨_종결한다() throws Exception {
    CrossRequest c = crossRequest();
    Granted g = c.granted();
    RequestFixture owner = g.owner();
    cancel(owner.cookie(), owner.coordinationId(), "{\"reason\":\"매물 거래 종료\"}")
        .andExpect(status().isOk());

    mockMvc
        .perform(deleteAs("/api/properties/" + owner.propertyId(), owner.cookie()))
        .andExpect(status().isNoContent());

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT revoke_reason FROM visit_property_apply_grant WHERE id = ? AND"
                    + " revoke_source = 'SYSTEM' AND revoked_at IS NOT NULL",
                String.class,
                g.grantId()))
        .isEqualTo("PROPERTY_ARCHIVED");
    assertThat(requestStatus(c.requestId())).isEqualTo("EXPIRED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT reason FROM visit_request_status_history WHERE request_id = ? AND"
                    + " from_status = 'PENDING' AND to_status = 'EXPIRED' AND source = 'SYSTEM'",
                String.class,
                c.requestId()))
        .isEqualTo("GRANT_REVOKED");
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_notice WHERE request_id = ? AND notice_type ="
                    + " 'GRANT_REVOKED'",
                c.requestId()))
        .isEqualTo(1);
    assertThat(coordinationStatus(c.coordinationId())).isEqualTo("FINAL_CONFIRMATION_REQUIRED");
    assertThat(
            count(
                "SELECT affected_request_count FROM visit_property_apply_grant_event WHERE"
                    + " grant_id = ? AND event_type = 'REVOKED' AND source = 'SYSTEM' AND reason ="
                    + " 'PROPERTY_ARCHIVED'",
                g.grantId()))
        .isEqualTo(1);
  }

  @Test
  void 매물을_가진_사무소는_다른_사무소_신청과_확정_방문을_읽기_전용으로_본다() throws Exception {
    CrossRequest c = crossRequest();
    RequestFixture owner = c.granted().owner();
    String requestsUrl = "/api/properties/" + owner.propertyId() + "/cross-office-requests";
    String schedulesUrl = "/api/properties/" + owner.propertyId() + "/cross-office-schedules";

    mockMvc
        .perform(authedGet(requestsUrl, owner.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].requestKind").value("NEW"))
        .andExpect(jsonPath("$.items[0].status").value("PENDING"))
        .andExpect(jsonPath("$.items[0].expectedDurationMinutes").value(30))
        .andExpect(jsonPath("$.items[0].closeReasonCode").doesNotExist())
        .andExpect(jsonPath("$.items[0].coordinationId").doesNotExist())
        .andExpect(jsonPath("$.items[0].requestNote").doesNotExist());

    String token = issueApproverToken(owner.cookie(), owner.propertyId(), owner.approvalId());
    selectNow(token, c.requestId()).andExpect(status().isOk());

    JsonNode schedules =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet(schedulesUrl, owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].result").value("SCHEDULED"))
                .andExpect(jsonPath("$.items[0].state").value("VALID"))
                .andExpect(jsonPath("$.items[0].confirmedRequestId").value(c.requestId()))
                .andReturn());
    assertThat(schedules.get("items").get(0).has("customerName")).isFalse();
    mockMvc
        .perform(authedGet(schedulesUrl + "?result=CANCELLED", owner.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));
    mockMvc
        .perform(
            authedGet(
                schedulesUrl + "?from=" + visitDay().plusDays(1) + "&to=" + visitDay().plusDays(2),
                owner.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));
    mockMvc
        .perform(authedGet(requestsUrl + "?status=PENDING", owner.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));

    Cookie deputy = cookieOf(staffIn(owner.owner().office(), OfficeMembershipRole.DEPUTY));
    assertError(mockMvc.perform(get(requestsUrl)), ErrorCode.UNAUTHENTICATED);
    assertError(mockMvc.perform(get(schedulesUrl)), ErrorCode.UNAUTHENTICATED);
    assertError(mockMvc.perform(authedGet(requestsUrl, deputy)), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(authedGet(schedulesUrl, deputy)), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(authedGet(requestsUrl, c.granted().grantee().cookie())),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(authedGet(schedulesUrl, c.granted().grantee().cookie())),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertFieldError(
        mockMvc.perform(authedGet(schedulesUrl + "?result=DONE", owner.cookie())),
        "result",
        "NOT_ALLOWED");
  }

  private CrossRequest crossRequestFrom(Granted g) throws Exception {
    long customer = insertCustomer(g.grantee().officeId(), g.grantee().membershipId(), "박수요");
    long coordinationId =
        createCoordination(
                g.grantee().cookie(),
                customer,
                null,
                today(),
                today().plusDays(10),
                g.owner().propertyId())
            .get("coordinationId")
            .longValue();
    return new CrossRequest(g, coordinationId, 0);
  }
}
