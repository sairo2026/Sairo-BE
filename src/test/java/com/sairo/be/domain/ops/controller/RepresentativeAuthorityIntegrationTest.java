package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

/** 대표 단독 운영 권한: 대표 결정, 위임 운영자, 일반 운영자 차단, 회수·세션 종료, 동시성, 감사 기록. */
@IntegrationTest
class RepresentativeAuthorityIntegrationTest extends OpsConsoleTestBase {

  private static final String POLICIES = "/api/ops/launch-promotion-policies";
  private static final String TARGETS = "/api/ops/launch-promotion-targets";
  private static final String PROMOTIONS = "/api/ops/promotions";

  private Operator representative(String name, OperatorRole... extra) {
    OperatorRole[] roles = new OperatorRole[extra.length + 4];
    roles[0] = OperatorRole.REPRESENTATIVE;
    roles[1] = OperatorRole.SECURITY_ADMIN;
    roles[2] = OperatorRole.OPS;
    roles[3] = OperatorRole.BILLING;
    System.arraycopy(extra, 0, roles, 4, extra.length);
    return operator(name, roles);
  }

  @Test
  void representativeApprovesOwnPolicyAloneAndTheAuditRecordsTheRealDecision() throws Exception {
    Operator ceo = representative("대표");
    Cookie session = sessionOf(ceo);
    Instant effective = Instant.now().plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    String body = policy(effective, "2027-04-30", "CEO-POLICY-1");

    long id = idOf(post(POLICIES, body, session).andExpect(status().isCreated()));
    assertError(post(POLICIES + "/" + id + "/approve", body, session), ErrorCode.STEP_UP_REQUIRED);
    stepUp(session);
    post(POLICIES + "/" + id + "/approve", body, session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));

    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_promotion_policy_revision WHERE id = ?"
                    + " AND proposed_by_operator_id = ? AND approved_by_operator_id = ?",
                id,
                ceo.id(),
                ceo.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM ops_audit_log WHERE action_type = 'REPRESENTATIVE_DECISION'"
                    + " AND operator_account_id = ? AND target_type = 'LAUNCH_PROMOTION_POLICY'"
                    + " AND target_id = ? AND detail LIKE 'action=LAUNCH_PROMOTION_POLICY_APPROVED%'",
                ceo.id(), id))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(DISTINCT operator_account_id) FROM ops_audit_log WHERE target_id = ?"
                    + " AND target_type = 'LAUNCH_PROMOTION_POLICY'",
                id))
        .as("두 번째 승인자를 만들어 기록하지 않는다")
        .isEqualTo(1);
  }

  @Test
  void representativeDesignatesSpecialTargetAndActivatesAndIssuesABenefitAlone() throws Exception {
    Operator ceo = representative("대표");
    Cookie session = sessionOf(ceo);
    stepUp(session);
    Office office = staff(OfficeMembershipRole.OWNER).office();
    String identity = target(office, "CEO-INTERVIEW-EVIDENCE");

    long targetId = idOf(post(TARGETS, identity, session).andExpect(status().isCreated()));
    post(TARGETS + "/" + targetId + "/approve", identity, session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));

    BillingFixtures fixtures = new BillingFixtures(jdbcTemplate);
    fixtures.standardPrice("2026-CEO", Instant.now().minus(400, ChronoUnit.DAYS));
    var owner = staff(OfficeMembershipRole.OWNER);
    long subscriptionId =
        fixtures.subscription(owner.office().getId()).prePaymentSince(Instant.now()).insert();
    Instant now = Instant.now();
    String campaign =
        "{\"name\":\"대표 혜택\",\"code\":\"CEO-SOLO-2026-A\",\"applicationStartsAt\":\""
            + kst(now.minusSeconds(60))
            + "\",\"applicationEndsAt\":\""
            + kst(now.plusSeconds(86_400))
            + "\",\"freeMonths\":2,\"maxOffices\":1}";
    long campaignId =
        idOf(post(PROMOTIONS + "/campaigns", campaign, session).andExpect(status().isCreated()));
    post(PROMOTIONS + "/campaigns/" + campaignId + "/activate", "{}", session)
        .andExpect(status().isOk());
    post(
            PROMOTIONS + "/campaigns/" + campaignId + "/grants",
            "{\"officeId\":" + owner.office().getId() + "}",
            session)
        .andExpect(status().isCreated());

    assertThat(
            count(
                "SELECT count(*) FROM promotion_campaign WHERE id = ? AND status = 'ACTIVE'"
                    + " AND created_by_operator_id = ? AND activated_by_operator_id = ?",
                campaignId,
                ceo.id(),
                ceo.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_promotion_target WHERE id = ?"
                    + " AND approved_by_operator_id = ?",
                targetId,
                ceo.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM ops_audit_log WHERE action_type = 'REPRESENTATIVE_DECISION'"
                    + " AND operator_account_id = ?",
                ceo.id()))
        .isEqualTo(2);
    assertThat(subscriptionId).isPositive();
  }

  @Test
  void delegatedOperatorKeepsIndependentApprovalAndCannotSelfApproveOrActOutsideItsRoles()
      throws Exception {
    Operator ceo = representative("대표");
    Operator delegate =
        operator("위임 운영자", OperatorRole.SECURITY_ADMIN, OperatorRole.OPS, OperatorRole.BILLING);
    Operator opsOnly = operator("운영 담당", OperatorRole.OPS);
    Cookie ceoSession = sessionOf(ceo);
    Cookie delegateSession = sessionOf(delegate);
    Cookie opsSession = sessionOf(opsOnly);
    stepUp(delegateSession);
    stepUp(opsSession);
    Instant effective = Instant.now().plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    String ceoBody = policy(effective, "2027-04-30", "CEO-POLICY-2");
    long ceoProposal = idOf(post(POLICIES, ceoBody, ceoSession).andExpect(status().isCreated()));

    assertError(
        post(POLICIES + "/" + ceoProposal + "/approve", ceoBody, opsSession), ErrorCode.FORBIDDEN);
    post(POLICIES + "/" + ceoProposal + "/approve", ceoBody, delegateSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));

    String delegateBody =
        policy(effective.plus(1, ChronoUnit.DAYS), "2027-05-31", "DELEGATE-POLICY-1");
    long delegateProposal =
        idOf(post(POLICIES, delegateBody, delegateSession).andExpect(status().isCreated()));
    assertError(
        post(POLICIES + "/" + delegateProposal + "/approve", delegateBody, delegateSession),
        ErrorCode.SELF_APPROVAL_FORBIDDEN);
    assertThatRejectedByDatabase(
        "UPDATE billing_launch_promotion_policy_revision SET approved_by_operator_id = ? WHERE id = ?",
        delegate.id(),
        delegateProposal);
    assertThat(auditCount("REPRESENTATIVE_DECISION")).isZero();
    assertThat(auditCount("LAUNCH_PROMOTION_POLICY_APPROVED")).isEqualTo(1);
  }

  @Test
  void ordinaryOperatorsAndNonOperatorsCannotAcquireChangeOrRevokeTheRepresentativeRole()
      throws Exception {
    Operator ceo = representative("대표");
    Operator admin =
        operator("보안관리자", OperatorRole.SECURITY_ADMIN, OperatorRole.OPS, OperatorRole.BILLING);
    Cookie adminSession = sessionOf(admin);
    stepUp(adminSession);
    String reason = "{\"reason\":\"권한 변경 시도\"}";
    String ceoPath = "/api/ops/operators/" + ceo.id();

    assertError(
        post("/api/ops/operators/" + admin.id() + "/representative", reason, adminSession),
        ErrorCode.FORBIDDEN);
    assertError(
        post(ceoPath + "/representative/revoke", reason, adminSession), ErrorCode.FORBIDDEN);
    assertError(
        post(
            "/api/ops/operators/" + admin.id() + "/roles",
            "{\"roles\":[\"SECURITY_ADMIN\",\"REPRESENTATIVE\"]}",
            adminSession),
        ErrorCode.REPRESENTATIVE_ROLE_NOT_ASSIGNABLE);
    assertError(
        post(ceoPath + "/roles", "{\"roles\":[\"OPS\"]}", adminSession), ErrorCode.FORBIDDEN);
    assertError(
        post(
            ceoPath + "/roles",
            "{\"roles\":[\"REPRESENTATIVE\",\"SECURITY_ADMIN\",\"OPS\",\"BILLING\"]}",
            adminSession),
        ErrorCode.FORBIDDEN);
    assertError(
        post(ceoPath + "/disable", "{\"reason\":\"시도\"}", adminSession), ErrorCode.FORBIDDEN);
    assertError(
        post(
            "/api/ops/operator-invitations",
            "{\"inviteeName\":\"새 대표\",\"inviteeEmail\":\"x@example.com\",\"roles\":[\"REPRESENTATIVE\"]}",
            adminSession),
        ErrorCode.INVALID_REQUEST);

    assertError(post(ceoPath + "/representative/revoke", reason, null), ErrorCode.UNAUTHENTICATED);
    Cookie member = memberSession(staff(OfficeMembershipRole.OWNER));
    assertError(
        post(ceoPath + "/representative/revoke", reason, member), ErrorCode.UNAUTHENTICATED);

    assertThat(
            count(
                "SELECT count(*) FROM operator_role_assignment WHERE role = 'REPRESENTATIVE'"
                    + " AND operator_account_id = ?",
                ceo.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM operator_role_assignment WHERE role = 'REPRESENTATIVE'"
                    + " AND operator_account_id = ?",
                admin.id()))
        .isZero();
    assertThat(auditCount("OPERATOR_REPRESENTATIVE_GRANTED")).isZero();
    assertThat(auditCount("OPERATOR_ROLE_REVOKED")).isZero();
  }

  @Test
  void revocationEndsSessionsKeepsTheLastRepresentativeAndRepresentativeMayChangeOwnRoles()
      throws Exception {
    Operator first = representative("대표");
    Operator second = representative("공동 대표");
    Cookie firstSession = sessionOf(first);
    Cookie secondSession = sessionOf(second);
    String reason = "{\"reason\":\"대표 권한 정리\"}";

    assertError(
        post("/api/ops/operators/" + first.id() + "/representative/revoke", reason, secondSession),
        ErrorCode.STEP_UP_REQUIRED);
    stepUp(secondSession);
    post("/api/ops/operators/" + first.id() + "/representative/revoke", reason, secondSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.representative").value(false))
        .andExpect(jsonPath("$.terminatedSessionCount").value(1))
        .andExpect(jsonPath("$.activeRepresentativeCount").value(1));
    assertError(
        mockMvc.perform(get("/api/ops/me").cookie(firstSession)), ErrorCode.UNAUTHENTICATED);

    Cookie demoted = sessionOf(first);
    stepUp(demoted);
    Instant effective = Instant.now().plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    String body = policy(effective, "2027-04-30", "DEMOTED-POLICY");
    long proposal = idOf(post(POLICIES, body, demoted).andExpect(status().isCreated()));
    assertError(
        post(POLICIES + "/" + proposal + "/approve", body, demoted),
        ErrorCode.SELF_APPROVAL_FORBIDDEN);
    assertError(
        post("/api/ops/operators/" + second.id() + "/representative/revoke", reason, demoted),
        ErrorCode.FORBIDDEN);

    assertError(
        post("/api/ops/operators/" + second.id() + "/representative/revoke", reason, secondSession),
        ErrorCode.LAST_REPRESENTATIVE);
    assertThatRejectedByDatabase(
        "DELETE FROM operator_role_assignment WHERE operator_account_id = ? AND role = ?",
        second.id(),
        "REPRESENTATIVE");
    assertThatRejectedByDatabase(
        "UPDATE operator_account SET status = 'DISABLED' WHERE id = ?", second.id());

    post("/api/ops/operators/" + first.id() + "/representative", reason, secondSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.representative").value(true))
        .andExpect(jsonPath("$.activeRepresentativeCount").value(2));
    assertThat(auditCount("OPERATOR_REPRESENTATIVE_REVOKED")).isEqualTo(1);
    assertThat(auditCount("OPERATOR_REPRESENTATIVE_GRANTED")).isEqualTo(1);

    post(
            "/api/ops/operators/" + second.id() + "/roles",
            "{\"roles\":[\"SECURITY_ADMIN\",\"OPS\",\"BILLING\",\"EXEC_VIEW\"]}",
            secondSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.roles.length()").value(5));
    assertThat(
            count(
                "SELECT count(*) FROM ops_audit_log WHERE action_type = 'REPRESENTATIVE_DECISION'"
                    + " AND operator_account_id = ? AND detail LIKE 'action=OPERATOR_ROLES_ASSIGNED%'",
                second.id()))
        .isEqualTo(1);
    post("/api/ops/operators/" + second.id() + "/representative/revoke", reason, secondSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.representative").value(false));
    assertError(
        mockMvc.perform(get("/api/ops/me").cookie(secondSession)), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void simultaneousRepresentativeApprovalsHaveExactlyOneWinnerAndOneDecisionRecord()
      throws Exception {
    Operator ceo = representative("대표");
    Cookie first = sessionOf(ceo);
    Cookie second = sessionOf(ceo);
    stepUp(first);
    stepUp(second);
    Instant effective = Instant.now().plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    String body = policy(effective, "2027-04-30", "CEO-RACE");
    long id = idOf(post(POLICIES, body, first).andExpect(status().isCreated()));

    CountDownLatch start = new CountDownLatch(1);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      Callable<MvcResult> one =
          () -> {
            start.await();
            return post(POLICIES + "/" + id + "/approve", body, first).andReturn();
          };
      Callable<MvcResult> two =
          () -> {
            start.await();
            return post(POLICIES + "/" + id + "/approve", body, second).andReturn();
          };
      var a = workers.submit(one);
      var b = workers.submit(two);
      start.countDown();
      assertThat(
              new int[] {
                a.get(20, TimeUnit.SECONDS).getResponse().getStatus(),
                b.get(20, TimeUnit.SECONDS).getResponse().getStatus()
              })
          .containsExactlyInAnyOrder(200, 409);
    }
    assertThat(auditCount("REPRESENTATIVE_DECISION")).isEqualTo(1);
    assertThat(auditCount("LAUNCH_PROMOTION_POLICY_APPROVED")).isEqualTo(1);
  }

  @Test
  void roleEditorMayResendTheServerRoleListButCannotGrantOrRevokeTheRepresentativeRoleWithIt()
      throws Exception {
    Operator ceo = representative("대표");
    Operator other = representative("공동 대표");
    Operator staffAdmin = operator("운영자", OperatorRole.SECURITY_ADMIN, OperatorRole.OPS);
    Operator admin = operator("보안관리자", OperatorRole.SECURITY_ADMIN);
    Cookie ceoSession = sessionOf(ceo);
    Cookie adminSession = sessionOf(admin);
    stepUp(ceoSession);
    stepUp(adminSession);

    String all =
        "{\"roles\":[\"REPRESENTATIVE\",\"SECURITY_ADMIN\",\"REVIEW\",\"SUPPORT\",\"BILLING\","
            + "\"MIGRATION\",\"PRIVACY\",\"OPS\",\"EXEC_VIEW\"]}";
    post("/api/ops/operators/" + other.id() + "/roles", all, ceoSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.roles.length()").value(9));
    post(
            "/api/ops/operators/" + other.id() + "/roles",
            "{\"roles\":[\"SECURITY_ADMIN\",\"OPS\"]}",
            ceoSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.roles.length()").value(3));
    assertThat(
            count(
                "SELECT count(*) FROM operator_role_assignment WHERE role = 'REPRESENTATIVE'"
                    + " AND operator_account_id = ?",
                other.id()))
        .as("목록에서 빠져도 대표 권한은 회수되지 않는다")
        .isEqualTo(1);

    assertError(
        post("/api/ops/operators/" + staffAdmin.id() + "/roles", all, ceoSession),
        ErrorCode.REPRESENTATIVE_ROLE_NOT_ASSIGNABLE);
    assertError(
        post(
            "/api/ops/operators/" + staffAdmin.id() + "/roles",
            "{\"roles\":[\"REPRESENTATIVE\",\"OPS\"]}",
            adminSession),
        ErrorCode.REPRESENTATIVE_ROLE_NOT_ASSIGNABLE);
    assertError(
        post(
            "/api/ops/operators/" + other.id() + "/roles",
            "{\"roles\":[\"REPRESENTATIVE\"]}",
            ceoSession),
        ErrorCode.INVALID_REQUEST);
    assertThat(
            count(
                "SELECT count(*) FROM operator_role_assignment WHERE role = 'REPRESENTATIVE'"
                    + " AND operator_account_id = ?",
                staffAdmin.id()))
        .isZero();
    assertThat(auditCount("OPERATOR_REPRESENTATIVE_GRANTED")).isZero();
    assertThat(auditCount("OPERATOR_REPRESENTATIVE_REVOKED")).isZero();
  }

  @Test
  void rawAccessLegalProvisionAndDeletionKeepTheTwoOperatorRuleEvenForTheRepresentative()
      throws Exception {
    Operator ceo = representative("대표", OperatorRole.PRIVACY, OperatorRole.SUPPORT);
    Cookie session = sessionOf(ceo);
    stepUp(session);
    Office office = staff(OfficeMembershipRole.OWNER).office();
    String request =
        "{\"requestType\":\"RAW_VIEW\",\"targetType\":\"OFFICE\",\"targetId\":"
            + office.getId()
            + ",\"purpose\":\"고객 문의 대응\",\"scope\":\"READ_ONLY\",\"requestedExpiresMinutes\":30,"
            + "\"basisType\":\"LEGAL_BASIS\",\"basisNote\":\"법적 근거 확인\"}";
    String created =
        post("/api/ops/raw-access-requests", request, session)
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    long own = Long.parseLong(created.replaceAll("(?s).*\"requestId\":(\\d+).*", "$1"));

    assertError(
        post("/api/ops/raw-access-requests/" + own + "/approve", "", session),
        ErrorCode.SELF_APPROVAL_FORBIDDEN);
    assertError(
        post("/api/ops/raw-access-requests/" + own + "/reject", "{\"reason\":\"사유\"}", session),
        ErrorCode.SELF_APPROVAL_FORBIDDEN);
    assertThat(auditCount("REPRESENTATIVE_DECISION")).isZero();

    for (String[] check :
        new String[][] {
          {"ops_approval_request", "approved_by_operator_id <> requested_by_operator_id"},
          {"ops_approval_request", "approved_by_operator_id <> beneficiary_operator_id"},
          {"ops_approval_request", "rejected_by_operator_id <> requested_by_operator_id"},
          {"legal_authority_request", "approved_by_operator_id <> recorded_by_operator_id"},
          {"deletion_queue", "executed_by_operator_id <> verified_by_operator_id"},
          {"deletion_queue", "hold_requested_by_operator_id <> hold_requested_approver_id"}
        }) {
      assertThat(
              count(
                  "SELECT count(*) FROM pg_constraint WHERE conrelid = ?::regclass AND contype = 'c'"
                      + " AND position(? IN pg_get_constraintdef(oid)) > 0",
                  check[0],
                  check[1]))
          .as("%s keeps %s", check[0], check[1])
          .isEqualTo(1);
    }
    assertThat(
            count(
                "SELECT count(*) FROM pg_trigger WHERE NOT tgisinternal AND tgname LIKE 'ops_guard%'"
                    + " AND tgrelid IN ('ops_approval_request'::regclass,"
                    + " 'legal_authority_request'::regclass, 'deletion_queue'::regclass)"))
        .isZero();
  }

  @Test
  void revocationRacingTheRepresentativeOwnDecisionNeverLeavesADecisionAfterTheRevocation()
      throws Exception {
    Operator first = representative("대표");
    Operator second = representative("공동 대표");
    Cookie firstSession = sessionOf(first);
    Cookie secondSession = sessionOf(second);
    stepUp(firstSession);
    stepUp(secondSession);
    Instant effective = Instant.now().plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    String body = policy(effective, "2027-04-30", "REVOKE-RACE");
    long id = idOf(post(POLICIES, body, firstSession).andExpect(status().isCreated()));
    String revoke = "/api/ops/operators/" + first.id() + "/representative/revoke";

    CountDownLatch start = new CountDownLatch(1);
    int approveStatus;
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      Callable<MvcResult> decide =
          () -> {
            start.await();
            return post(POLICIES + "/" + id + "/approve", body, firstSession).andReturn();
          };
      Callable<MvcResult> revocation =
          () -> {
            start.await();
            return post(revoke, "{\"reason\":\"동시 회수 시험\"}", secondSession).andReturn();
          };
      var decision = workers.submit(decide);
      var revoked = workers.submit(revocation);
      start.countDown();
      assertThat(revoked.get(20, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(200);
      approveStatus = decision.get(20, TimeUnit.SECONDS).getResponse().getStatus();
    }
    assertThat(approveStatus).isIn(200, 401, 403);
    long revocationAudit =
        count(
            "SELECT id FROM ops_audit_log WHERE action_type = 'OPERATOR_REPRESENTATIVE_REVOKED'"
                + " AND target_id = ?",
            first.id());
    if (approveStatus == 200) {
      assertThat(
              count(
                  "SELECT count(*) FROM ops_audit_log WHERE action_type = 'REPRESENTATIVE_DECISION'"
                      + " AND operator_account_id = ? AND target_id = ? AND id < ?",
                  first.id(),
                  id,
                  revocationAudit))
          .as("대표 결정은 회수보다 먼저 확정된다")
          .isEqualTo(1);
    } else {
      assertThat(
              count(
                  "SELECT count(*) FROM billing_launch_promotion_policy_revision WHERE id = ?"
                      + " AND approved_at IS NULL",
                  id))
          .isEqualTo(1);
      assertThat(auditCount("REPRESENTATIVE_DECISION")).isZero();
    }
    assertThat(
            count(
                "SELECT count(*) FROM operator_role_assignment WHERE role = 'REPRESENTATIVE'"
                    + " AND operator_account_id = ?",
                first.id()))
        .isZero();
  }

  private void assertThatRejectedByDatabase(String sql, Object... args) {
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbcTemplate.update(sql, args))
        .isInstanceOf(DataAccessException.class);
  }

  private static long idOf(ResultActions result) throws Exception {
    String body = result.andReturn().getResponse().getContentAsString();
    return Long.parseLong(body.replaceAll("(?s).*?\"id\":(\\d+).*", "$1"));
  }

  private static String policy(Instant effective, String through, String evidence) {
    return "{\"action\":\"EXTEND\",\"effectiveAt\":\""
        + effective
        + "\",\"joinedFrom\":\"2026-12-07\",\"joinedThrough\":\""
        + through
        + "\",\"freeCalendarMonths\":3,\"evidenceReference\":\""
        + evidence
        + "\"}";
  }

  private static String target(Office office, String evidence) {
    return "{\"registrationAuthority\":\""
        + office.getRegistrationAuthority()
        + "\",\"realEstateLicenseNumber\":\""
        + office.getRealEstateLicenseNumber()
        + "\",\"offer\":\"INTERVIEW\",\"evidenceReference\":\""
        + evidence
        + "\"}";
  }

  private static String kst(Instant at) {
    return OffsetDateTime.ofInstant(at, ZoneOffset.ofHours(9)).toString();
  }

  @SuppressWarnings("unused")
  private ResultActions json(String path, String body, Cookie cookie) throws Exception {
    return mockMvc.perform(jsonPost(path, body, cookie));
  }
}
